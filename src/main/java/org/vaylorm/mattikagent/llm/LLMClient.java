package org.vaylorm.mattikagent.llm;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.diagnostics.AgentDebugLogger;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import org.vaylorm.mattikagent.agent.ReActContextBudget;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** OpenAI-compatible transport with cancellable attempts, an absolute task deadline and typed telemetry. */
public class LLMClient {
    private static final int MAX_ATTEMPTS = 3;
    private static final long POLL_MS = 100L;
    private static final long MAX_BACKOFF_MS = TimeUnit.MINUTES.toMillis(5);
    private static final int DEBUG_PAYLOAD_MAX_CHARS = 100_000;
    private static final Pattern COOLDOWN_PATTERN = Pattern.compile("(?:cooldown\\s+wait|wait|retry\\s+after)\\s+(\\d+)s?", Pattern.CASE_INSENSITIVE);

    private final HttpClient httpClient;
    private final AgentConfig config;
    private final Logger logger;
    private final AgentDebugLogger debugLogger;
    private final Gson gson = new Gson();
    private final ConcurrentHashMap<String, Pending> inFlight = new ConcurrentHashMap<>();
    private final AtomicLong cancellationEpoch = new AtomicLong();
    private final ThreadLocal<CallContext> callContext = new ThreadLocal<>();
    private final ReentrantLock metadataLock = new ReentrantLock();
    private final ConcurrentHashMap<MetadataKey, CachedLimits> limitsCache = new ConcurrentHashMap<>();

    private record MetadataKey(String endpoint, String model, String credentials) {
        @Override public String toString() { return "[metadata key]"; }
    }
    private record CachedLimits(ModelLimits limits, long expiresAt) {}

    /** Zero context/input means unknown, never an inferred model-family limit. */
    public record ModelLimits(int outputTokens, int contextTokens, int inputTokens, String source) {
        public boolean hasContext() { return contextTokens > 0; }
        public int safeInputTokens(boolean tiger) {
            if (!hasContext()) return inputTokens > 0 ? inputTokens : Integer.MAX_VALUE;
            int reserve = Math.max(256, contextTokens / 50);
            int minimumOutput = Math.min(outputTokens, Math.max(1, contextTokens / 10));
            int room = Math.max(1, contextTokens - minimumOutput - reserve);
            if (tiger) room = Math.min(room, (int) (contextTokens * 0.8));
            return inputTokens > 0 ? Math.min(room, inputTokens) : room;
        }
        public int outputForEstimatedInput(long estimatedInput) {
            if (!hasContext()) return outputTokens;
            long reserve = Math.max(256, contextTokens / 50);
            long room = (long)contextTokens - Math.max(0, estimatedInput) - reserve;
            if (room < 1) throw new IllegalArgumentException("No available output headroom");
            return (int)Math.min(outputTokens, room);
        }
    }

    private ModelLimits fallback(String reason) {
        return new ModelLimits(config.getLlmMaxTokens(), 0, 0, reason);
    }

    /** Fetch cached metadata only for the exact configured gateway/model. */
    public ModelLimits resolveModelLimits(AtomicBoolean signal, long deadline) throws IOException, InterruptedException {
        if (!config.isAutoModelLimitsEnabled() || getClass() != LLMClient.class)
            return fallback("configured");
        long epoch = cancellationEpoch.get();
        checkActive(signal, epoch, deadline);
        String base = config.getLlmBaseUrl().replaceAll("/+$", "");
        String endpoint = base.endsWith("/chat/completions")
                ? base.substring(0, base.length() - "/chat/completions".length()) + "/models" : base + "/models";
        MetadataKey key = new MetadataKey(endpoint, config.getLlmModel(), config.getLlmApiKey());
        CachedLimits cached = limitsCache.get(key);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) return cached.limits();
        long metaDeadline = Math.min(deadline, saturatedAdd(System.currentTimeMillis(), 4000));
        boolean acquired = false;
        try {
            while (!(acquired = metadataLock.tryLock(Math.min(100L, remainingMs(metaDeadline)), TimeUnit.MILLISECONDS))) {
                checkActive(signal, epoch, deadline);
            }
            cached = limitsCache.get(key);
            if (cached != null && cached.expiresAt() > System.currentTimeMillis()) return cached.limits();
            ModelLimits limits;
            try {
                URI uri = URI.create(endpoint);
                if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                        || uri.getRawFragment() != null || !(uri.getScheme().equals("http") || uri.getScheme().equals("https")))
                    return fallback("invalid_metadata_endpoint");
                long timeout = remainingMs(metaDeadline);
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .header("Authorization", "Bearer " + key.credentials())
                        .timeout(Duration.ofMillis(timeout)).GET().build();
                HttpResponse<String> response = sendCancellable(request, signal, epoch, metaDeadline, deadline);
                limits = response.statusCode() == 200 && response.body().length() <= 2_000_000
                        ? parseModelLimits(response.body(), key.model(), config.getLlmMaxTokens())
                        : fallback("metadata_unavailable");
            } catch (IOException | RuntimeException unavailable) {
                checkActive(signal, epoch, deadline);
                limits = fallback("metadata_unavailable");
            }
            if (limitsCache.size() >= 32) limitsCache.clear();
            long ttl = limits.source().startsWith("verified") ? 600_000L : 60_000L;
            limitsCache.put(key, new CachedLimits(limits, saturatedAdd(System.currentTimeMillis(), ttl)));
            logger.info("[LLMClient] Model limits: " + limits.source() + ", output=" + limits.outputTokens()
                    + ", context=" + limits.contextTokens() + ", input=" + limits.inputTokens());
            return limits;
        } catch (DeadlineExceededException expired) {
            checkActive(signal, epoch, deadline);
            return fallback("metadata_timeout");
        } finally {
            if (acquired) metadataLock.unlock();
        }
    }

    static ModelLimits parseModelLimits(String raw, String model, int fallbackOutput) {
        ModelLimits fallback = new ModelLimits(fallbackOutput, 0, 0, "metadata_invalid_or_missing");
        try {
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            JsonObject exact = null;
            for (JsonElement element : root.getAsJsonArray("data")) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                if (stringValue(item.get("id")) && model.equals(item.get("id").getAsString())) {
                    if (exact != null) return fallback; // contradictory duplicate IDs
                    exact = item;
                }
            }
            if (exact == null) return new ModelLimits(fallbackOutput, 0, 0, "model_not_listed");
            int context = equivalentLimit(exact, "context_window", "contextWindow", "context_length", "max_context_tokens");
            int input = equivalentLimit(exact, "max_input_tokens", "input_token_limit");
            int output = equivalentLimit(exact, "max_output_tokens", "max_completion_tokens", "output_token_limit");
            // max_tokens alone is ambiguous: different gateways use it for context or output.
            // Never promote it to a verified output maximum.
            if (context > 0 && (input > context || output >= context)) return fallback;
            if (context == 0 && input == 0 && output == 0) return fallback;
            int chosen = output > 0 ? output : fallbackOutput;
            // Configured output remains the fallback ceiling; reserve headroom per actual request.
            return new ModelLimits(chosen, context, input,
                    output > 0 ? "verified_output" : "verified_context_configured_output");
        } catch (RuntimeException invalid) {
            return fallback;
        }
    }

    private static int equivalentLimit(JsonObject item, String... names) {
        int result = 0;
        for (String name : names) {
            JsonElement value = item.get(name);
            if (value == null || value.isJsonNull()) continue;
            if (!value.isJsonPrimitive()) throw new IllegalArgumentException("Invalid limits");
            int candidate = new java.math.BigDecimal(value.getAsString()).intValueExact();
            if (candidate < 1 || candidate > 100_000_000 || (result > 0 && result != candidate))
                throw new IllegalArgumentException("Invalid or conflicting limits");
            result = candidate;
        }
        return result;
    }

    private record Pending(long epoch, CompletableFuture<HttpResponse<String>> future) {}
    private record CallContext(String taskId, int iteration, long deadlineMs, long estimatedPromptTokens, long outputAllowance) {}
    private static final CallContext UNBOUNDED = new CallContext(null, -1, Long.MAX_VALUE, 0, Long.MAX_VALUE);

    public LLMClient(AgentConfig config, Logger logger) { this(config, logger, null); }

    public LLMClient(AgentConfig config, Logger logger, AgentDebugLogger debugLogger) {
        this.config = config;
        this.logger = logger;
        this.debugLogger = debugLogger;
        this.httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build();
    }

    public LLMResponse chat(JsonArray messages, JsonArray tools) throws IOException, InterruptedException {
        return chat(messages, tools, "auto", null);
    }

    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice) throws IOException, InterruptedException {
        return chat(messages, tools, toolChoice, null);
    }

    /** Legacy overload retained for alternate/mock providers. */
    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice,
                            AtomicBoolean cancelSignal) throws IOException, InterruptedException {
        CallContext context = callContext.get();
        return transport(messages, tools, toolChoice, cancelSignal, context == null ? UNBOUNDED : context);
    }

    /**
     * deadlineMs is an ABSOLUTE epoch time, not a duration. Every attempt, response wait and
     * retry delay shares it. The virtual legacy overload remains overridable by test/custom clients.
     */
    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice,
                            AtomicBoolean cancelSignal, String taskId, int iteration, long deadlineMs)
            throws IOException, InterruptedException {
        return chat(messages, tools, toolChoice, cancelSignal, taskId, iteration, deadlineMs, 0);
    }

    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice,
                            AtomicBoolean cancelSignal, String taskId, int iteration, long deadlineMs,
                            long estimatedPromptTokens) throws IOException, InterruptedException {
        return chat(messages,tools,toolChoice,cancelSignal,taskId,iteration,deadlineMs,estimatedPromptTokens,Long.MAX_VALUE);
    }

    /** The ingress quota may restrict output independently from gateway metadata. */
    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice,
                            AtomicBoolean cancelSignal, String taskId, int iteration, long deadlineMs,
                            long estimatedPromptTokens, long outputAllowance) throws IOException, InterruptedException {
        CallContext previous = callContext.get();
        callContext.set(new CallContext(taskId, iteration, deadlineMs, estimatedPromptTokens, outputAllowance));
        try {
            if (cancelSignal != null && cancelSignal.get()) throw cancelled();
            remainingMs(deadlineMs);
            return chat(messages, tools, toolChoice, cancelSignal);
        } finally {
            if (previous == null) callContext.remove(); else callContext.set(previous);
        }
    }

    private LLMResponse transport(JsonArray messages, JsonArray tools, String toolChoice,
                                  AtomicBoolean cancelSignal, CallContext context)
            throws IOException, InterruptedException {
        long epoch = cancellationEpoch.get();
        checkActive(cancelSignal, epoch, context.deadlineMs());

        String base = config.getLlmBaseUrl().replaceAll("/+$", "");
        String endpoint = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
        JsonObject body = new JsonObject();
        body.addProperty("model", config.getLlmModel());
        // Stable schema group before task-dependent conversation and sampling limits.
        // Providers may reserialize the JSON; byte order alone is not a cache contract.
        if (tools != null && !tools.isEmpty()) body.add("tools", PromptCachePrefix.canonical(tools));
        body.add("messages", messages);
        body.addProperty("temperature", config.getLlmTemperature());
        ModelLimits limits = resolveModelLimits(cancelSignal, context.deadlineMs());
        long estimatedInput = Math.max(context.estimatedPromptTokens(), ReActContextBudget.estimateTokens(messages, tools));
        int effectiveOutput;
        try {
            if (limits.inputTokens() > 0 && estimatedInput > limits.inputTokens())
                throw new IllegalArgumentException("Input exceeds discovered model limit");
            effectiveOutput = (int)Math.min(limits.outputForEstimatedInput(estimatedInput),context.outputAllowance());
            if(effectiveOutput < 1) throw new IllegalArgumentException("No output allowance");
        } catch (IllegalArgumentException unsafe) {
            throw new IOException("LLM request would exceed discovered context window");
        }
        body.addProperty("max_tokens", effectiveOutput);
        if (tools != null && !tools.isEmpty()) {
            body.addProperty("tool_choice", toolChoice == null || toolChoice.isBlank() ? "auto" : toolChoice);
        }
        String requestJson = gson.toJson(body);
        String requestId = UUID.randomUUID().toString();
        long requestStartedAt = System.nanoTime();
        long timeoutMs = TimeUnit.SECONDS.toMillis(Math.max(1, config.getLlmTimeoutSeconds()));

        if (debugLogger != null) {
            JsonObject req = eventData(context, requestId, 0, requestStartedAt, requestStartedAt);
            req.addProperty("endpoint", safeEndpoint(endpoint));
            req.addProperty("model", config.getLlmModel());
            req.addProperty("message_count", messages.size());
            req.addProperty("tool_count", tools == null ? 0 : tools.size());
            req.addProperty("request_chars", requestJson.length());
            req.add("cache_prefix", PromptCachePrefix.diagnostics(messages, tools));
            req.addProperty("model_limits_source", limits.source());
            req.addProperty("estimated_input_tokens", estimatedInput);
            req.addProperty("max_output_tokens_effective", effectiveOutput);
            req.addProperty("max_output_tokens_ceiling", limits.outputTokens());
            // Preserve explicit payload opt-in, but never emit unbounded debug records.
            if (config.isDebugLogPayloads() && requestJson.length() <= DEBUG_PAYLOAD_MAX_CHARS) {
                JsonObject loggedBody = body.deepCopy();
                if (loggedBody.has("tools")) {
                    JsonArray toolNames = new JsonArray();
                    for (JsonElement t : tools) {
                        if (t.isJsonObject() && t.getAsJsonObject().has("function")
                                && t.getAsJsonObject().get("function").isJsonObject()) {
                            JsonObject fn = t.getAsJsonObject().getAsJsonObject("function");
                            if (fn.has("name")) toolNames.add(fn.get("name"));
                        }
                    }
                    loggedBody.remove("tools");
                    loggedBody.add("tool_names", toolNames);
                }
                req.add("request_body", loggedBody);
            } else if (config.isDebugLogPayloads()) {
                req.addProperty("payload_omitted", "size_limit");
            }
            debugLogger.event("llm.request", req);
            if(debugLogger.isDeveloperContextShapeEnabled()){
                JsonObject shape=new JsonObject();shape.addProperty("task_id",context.taskId());
                shape.addProperty("request_id",requestId);
                for(String role:java.util.List.of("system","user","assistant","tool")){
                    long count=0,chars=0;
                    for(JsonElement message:messages){
                        if(message.isJsonObject()&&message.getAsJsonObject().has("role")
                                &&role.equals(message.getAsJsonObject().get("role").getAsString())){
                            count++;JsonElement content=message.getAsJsonObject().get("content");
                            if(content!=null&&content.isJsonPrimitive()&&content.getAsJsonPrimitive().isString())chars+=content.getAsString().length();
                        }
                    }
                    shape.addProperty(role+"_messages",count);shape.addProperty(role+"_chars",chars);
                }
                debugLogger.developerOnlyEvent("context.shape",shape);
            }
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            long attemptStartedAt = System.nanoTime();
            Integer status = null;
            boolean errorLogged = false;
            try {
                checkActive(cancelSignal, epoch, context.deadlineMs());
                long attemptTimeout = Math.min(timeoutMs, remainingMs(context.deadlineMs()));
                long attemptDeadline = Math.min(context.deadlineMs(), saturatedAdd(System.currentTimeMillis(), attemptTimeout));
                logAttempt(context, requestId, attempt, attemptStartedAt, requestStartedAt, attemptTimeout);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + config.getLlmApiKey())
                        .timeout(Duration.ofMillis(attemptTimeout))
                        .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                        .build();

                HttpResponse<String> http = sendCancellable(request, cancelSignal, epoch, attemptDeadline, context.deadlineMs());
                status = http.statusCode();
                String raw = http.body() == null ? "" : http.body();
                if (status >= 200 && status < 300) {
                    LLMResponse result;
                    try {
                        result = parseResponse(raw);
                    } catch (InvalidProviderResponseException invalid) {
                        logResponse(context, requestId, attempt, attemptStartedAt, requestStartedAt, status, raw, null, invalid.code);
                        throw invalid;
                    }
                    logResponse(context, requestId, attempt, attemptStartedAt, requestStartedAt, status, raw, result, null);
                    return result;
                }

                String code = providerCode(raw, status);
                logResponse(context, requestId, attempt, attemptStartedAt, requestStartedAt, status, raw, null, code);
                boolean rateLimitHint = http.headers().firstValue("Retry-After").map(LLMClient::parseRetryAfterMs).orElse(0L) > 0
                        || parseCooldownMs(raw) > 0 || raw.toLowerCase(Locale.ROOT).matches("(?s).*(rate[_ -]?limit|too many requests|throttl|cooldown).*");
                boolean retryable = (status == 429 && "RATE_LIMIT".equals(code) && rateLimitHint)
                        || (status >= 500 && status < 600 && !"QUOTA_EXHAUSTED".equals(code));
                long delay = retryable ? backoffMs(http, raw, attempt) : 0L;
                if (!retryable || attempt == MAX_ATTEMPTS || delay > MAX_BACKOFF_MS) throw new ProviderStatusException(status, code, retryable, delay);
                logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        "ProviderStatusException", code, true);
                errorLogged = true;
                logger.warning("[LLMClient] HTTP " + status + " (" + code + "), повтор " + (attempt + 1));
                sleepCancellable(delay, cancelSignal, epoch, context.deadlineMs());
            } catch (InterruptedException stopped) {
                if (!errorLogged) logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        "InterruptedException", "CANCELLED", false);
                else logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        "InterruptedException", "BACKOFF_CANCELLED", false);
                throw stopped;
            } catch (DeadlineExceededException expired) {
                logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        expired.getClass().getSimpleName(), "DEADLINE_EXCEEDED", false);
                throw expired;
            } catch (ProviderStatusException terminal) {
                if (!errorLogged) logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        terminal.getClass().getSimpleName(), terminal.code, false);
                throw terminal;
            } catch (InvalidProviderResponseException invalid) {
                if (!errorLogged) logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        invalid.getClass().getSimpleName(), invalid.code, false);
                throw invalid; // HTTP success with malformed data is not a transient network failure.
            } catch (IOException network) {
                // Transport failures without an HTTP response may retry. A response was already
                // received iff status != null, in which case retrying here would double-handle it.
                boolean retryable = status == null && attempt < MAX_ATTEMPTS;
                String code = network instanceof HttpTimeoutException ? "ATTEMPT_TIMEOUT" : "NETWORK_ERROR";
                logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        network.getClass().getSimpleName(), code, retryable);
                if (!retryable) throw status == null ? new TransientProviderException(code, 0) : new IOException("LLM transport: " + code);
                logger.warning("[LLMClient] " + code + ", попытка " + attempt + "/" + MAX_ATTEMPTS);
                try {
                    sleepCancellable(attempt * 2000L, cancelSignal, epoch, context.deadlineMs());
                } catch (InterruptedException | DeadlineExceededException stopped) {
                    logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, null,
                            stopped.getClass().getSimpleName(),
                            stopped instanceof DeadlineExceededException ? "DEADLINE_EXCEEDED" : "BACKOFF_CANCELLED", false);
                    throw stopped;
                }
            } catch (RuntimeException invalid) {
                // Never include request URI, credentials, raw provider body or exception text in logs.
                logError(context, requestId, attempt, attemptStartedAt, requestStartedAt, status,
                        invalid.getClass().getSimpleName(), "INVALID_TRANSPORT_CONFIGURATION", false);
                throw new IOException("LLM transport: INVALID_TRANSPORT_CONFIGURATION");
            }
        }
        throw new IOException("LLM transport: attempts exhausted");
    }

    private HttpResponse<String> sendCancellable(HttpRequest request, AtomicBoolean signal, long epoch,
                                                  long attemptDeadline, long taskDeadline)
            throws IOException, InterruptedException {
        checkActive(signal, epoch, taskDeadline);
        CompletableFuture<HttpResponse<String>> future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        String key = UUID.randomUUID().toString();
        Pending pending = new Pending(epoch, future);
        inFlight.put(key, pending);
        try {
            while (true) {
                checkActive(signal, epoch, taskDeadline);
                long remaining = remainingMs(attemptDeadline);
                try {
                    return future.get(Math.min(POLL_MS, remaining), TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Poll both the signal and the absolute deadline, even while the body is arriving.
                } catch (CancellationException cancelled) {
                    throw cancelled();
                } catch (ExecutionException failed) {
                    Throwable cause = failed.getCause();
                    if (cause instanceof CancellationException) throw cancelled();
                    if (cause instanceof IOException io) throw io;
                    throw new IOException("HTTP transport failed: " + cause.getClass().getSimpleName());
                }
            }
        } catch (DeadlineExceededException expired) {
            if (taskDeadline <= System.currentTimeMillis()) throw expired;
            throw new HttpTimeoutException("LLM attempt deadline exceeded");
        } finally {
            inFlight.remove(key, pending);
            if (!future.isDone()) future.cancel(true);
        }
    }

    /** Cancels actual HTTP exchanges, and wakes logical calls currently in retry backoff. */
    public void cancelAll() {
        long next = cancellationEpoch.incrementAndGet();
        inFlight.forEach((key, pending) -> {
            if (pending.epoch() < next) pending.future().cancel(true);
        });
    }

    private void checkActive(AtomicBoolean signal, long epoch, long deadline) throws InterruptedException, DeadlineExceededException {
        if (Thread.currentThread().isInterrupted() || (signal != null && signal.get()) || cancellationEpoch.get() != epoch)
            throw cancelled();
        remainingMs(deadline);
    }

    private void sleepCancellable(long delay, AtomicBoolean signal, long epoch, long deadline)
            throws InterruptedException, DeadlineExceededException {
        checkActive(signal, epoch, deadline);
        if (delay >= remainingMs(deadline)) throw new DeadlineExceededException(); // no time left for another attempt
        long wake = saturatedAdd(System.currentTimeMillis(), delay);
        while (wake > System.currentTimeMillis()) {
            checkActive(signal, epoch, deadline);
            long left = wake - System.currentTimeMillis();
            if (left <= 0) break;
            Thread.sleep(Math.min(POLL_MS, Math.min(left, remainingMs(deadline))));
        }
        checkActive(signal, epoch, deadline);
    }

    private static long remainingMs(long deadline) throws DeadlineExceededException {
        if (deadline == Long.MAX_VALUE) return Long.MAX_VALUE;
        long now = System.currentTimeMillis();
        if (deadline <= now) throw new DeadlineExceededException();
        return deadline - now;
    }

    private static long saturatedAdd(long value, long delta) {
        return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
    }

    private static InterruptedException cancelled() { return new InterruptedException("Запрос LLM отменён"); }

    private long backoffMs(HttpResponse<String> response, String body, int attempt) {
        long explicit = parseCooldownMs(body);
        long header = response.headers().firstValue("Retry-After").map(LLMClient::parseRetryAfterMs).orElse(0L);
        long fallback = attempt * (response.statusCode() == 429 ? 3000L : 2500L);
        return Math.max(Math.max(explicit, header), fallback);
    }

    private static long parseCooldownMs(String body) {
        Matcher match = COOLDOWN_PATTERN.matcher(body);
        if (match.find()) {
            try {
                return Math.multiplyExact(Long.parseLong(match.group(1)), 1000L);
            } catch (ArithmeticException | NumberFormatException ignored) {
                return Long.MAX_VALUE;
            }
        }
        return 0L;
    }

    private static long parseRetryAfterMs(String value) {
        try {
            long seconds = Long.parseLong(value.trim());
            return Math.max(0, Math.multiplyExact(seconds, 1000L));
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        } catch (RuntimeException ignored) {
            try {
                return Math.max(0, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli() - System.currentTimeMillis());
            } catch (RuntimeException invalid) {
                return 0;
            }
        }
    }

    private static String providerCode(String body, int status) {
        String lower = body.toLowerCase(Locale.ROOT);
        if (status == 402 || lower.contains("insufficient_quota") || lower.contains("billing_hard_limit")
                || lower.contains("insufficient balance") || lower.contains("quota_exhausted")
                || lower.contains("insufficient_credit") || lower.contains("insufficient funds")
                || lower.contains("credits exhausted") || lower.contains("payment required"))
            return "QUOTA_EXHAUSTED";
        return switch (status) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "AUTHENTICATION_FAILED";
            case 403 -> "FORBIDDEN";
            case 404 -> "ENDPOINT_OR_MODEL_NOT_FOUND";
            case 429 -> "RATE_LIMIT";
            default -> status >= 500 && status < 600 ? "PROVIDER_UNAVAILABLE" : "HTTP_ERROR";
        };
    }

    private static LLMResponse parseResponse(String raw) throws InvalidProviderResponseException {
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) throw new InvalidProviderResponseException("INVALID_RESPONSE_OBJECT");
            JsonObject object = parsed.getAsJsonObject();
            if (object.has("error") && !object.get("error").isJsonNull())
                throw new InvalidProviderResponseException("QUOTA_EXHAUSTED".equals(providerCode(raw, 200))
                        ? "QUOTA_EXHAUSTED" : "PROVIDER_API_ERROR");
            JsonElement choices = object.get("choices");
            if (choices == null || !choices.isJsonArray() || choices.getAsJsonArray().isEmpty()
                    || !choices.getAsJsonArray().get(0).isJsonObject())
                throw new InvalidProviderResponseException("INVALID_CHOICES");
            JsonObject choice = choices.getAsJsonArray().get(0).getAsJsonObject();
            JsonElement msg = choice.get("message");
            if (msg == null || !msg.isJsonObject()) throw new InvalidProviderResponseException("INVALID_MESSAGE");
            JsonObject message = msg.getAsJsonObject();
            for (String field : new String[]{"content", "reasoning_content", "thought", "role"}) {
                JsonElement val = message.get(field);
                if (val != null && !val.isJsonNull() && (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()))
                    throw new InvalidProviderResponseException("INVALID_MESSAGE_FIELD");
            }
            if (message.has("role") && !message.get("role").isJsonNull()
                    && !"assistant".equals(message.get("role").getAsString()))
                throw new InvalidProviderResponseException("INVALID_MESSAGE_ROLE");
            if (!message.has("content") && !message.has("tool_calls") && !message.has("reasoning_content")
                    && !message.has("thought") && !message.has("refusal"))
                throw new InvalidProviderResponseException("INVALID_MESSAGE");
            JsonElement finish = choice.get("finish_reason");
            if (finish != null && !finish.isJsonNull() && (!finish.isJsonPrimitive() || !finish.getAsJsonPrimitive().isString()))
                throw new InvalidProviderResponseException("INVALID_FINISH_REASON");
            JsonElement calls = message.get("tool_calls");
            if (calls != null && !calls.isJsonNull()) {
                if (!calls.isJsonArray()) throw new InvalidProviderResponseException("INVALID_TOOL_CALLS");
                Set<String> ids = new HashSet<>();
                for (JsonElement call : calls.getAsJsonArray()) {
                    if (!call.isJsonObject()) throw new InvalidProviderResponseException("INVALID_TOOL_CALL");
                    JsonObject tc = call.getAsJsonObject();
                    if (!nonBlankString(tc.get("id")) || !ids.add(tc.get("id").getAsString())
                            || tc.get("function") == null || !tc.get("function").isJsonObject())
                        throw new InvalidProviderResponseException("INVALID_TOOL_CALL");
                    JsonObject fn = tc.getAsJsonObject("function");
                    if (!nonBlankString(fn.get("name")) || !stringValue(fn.get("arguments")))
                        throw new InvalidProviderResponseException("INVALID_TOOL_CALL");
                    // Argument JSON validation is a task-level batch preflight: finish_reason=length
                    // and a syntactically truncated arguments string must reach the engine for recovery.
                }
            }
            return LLMResponse.fromJson(object);
        } catch (InvalidProviderResponseException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw new InvalidProviderResponseException("MALFORMED_PROVIDER_RESPONSE");
        }
    }

    private static boolean stringValue(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static boolean nonBlankString(JsonElement value) {
        return stringValue(value) && !value.getAsString().isBlank();
    }

    private static JsonObject eventData(CallContext context, String requestId, int attempt, long start, long requestStart) {
        JsonObject event = new JsonObject();
        event.addProperty("request_id", requestId);
        if (context.taskId() != null) event.addProperty("task_id", context.taskId());
        if (context.iteration() >= 0) event.addProperty("iteration", context.iteration());
        if (attempt > 0) event.addProperty("attempt", attempt);
        // Keep duration_ms cumulative for backwards compatibility with the historical audit.
        long now = System.nanoTime();
        event.addProperty("duration_ms", TimeUnit.NANOSECONDS.toMillis(now - requestStart));
        event.addProperty("attempt_duration_ms", TimeUnit.NANOSECONDS.toMillis(now - start));
        return event;
    }

    private void logAttempt(CallContext c, String id, int attempt, long start, long requestStart, long timeout) {
        if (debugLogger == null) return;
        JsonObject event = eventData(c, id, attempt, start, requestStart);
        event.addProperty("timeout_ms", timeout);
        debugLogger.event("llm.attempt", event);
    }

    private void logResponse(CallContext c, String id, int attempt, long start, long requestStart, int status,
                             String raw, LLMResponse parsed, String errorCode) {
        if (debugLogger == null) return;
        JsonObject event = eventData(c, id, attempt, start, requestStart);
        event.addProperty("status", status);
        event.addProperty("response_chars", raw.length());
        if (parsed != null) {
            event.addProperty("finish_reason", parsed.getFinishReason());
            event.addProperty("output_content_chars", parsed.getContent().length());
            event.addProperty("output_tool_calls", parsed.getToolCalls().size());
            event.addProperty("prompt_tokens", parsed.getPromptTokens());
            event.addProperty("completion_tokens", parsed.getCompletionTokens());
            event.addProperty("total_tokens", parsed.getTotalTokens());
            event.addProperty("cached_tokens", parsed.getCachedTokens());
            JsonObject usage = null;
            try {
                JsonElement candidate = JsonParser.parseString(raw).getAsJsonObject().get("usage");
                if (candidate != null && candidate.isJsonObject()) usage = candidate.getAsJsonObject();
            } catch (RuntimeException ignored) {}
            var cacheUsage = PromptCachePrefix.cacheUsage(usage, parsed.getPromptTokens());
            event.addProperty("cache_usage_field", cacheUsage.field());
            event.addProperty("cache_usage_reported", !"unreported".equals(cacheUsage.field()));
            if (config.isDebugLogPayloads() && raw.length() <= DEBUG_PAYLOAD_MAX_CHARS)
                event.addProperty("response_body", raw);
        } else if (errorCode != null) {
            event.addProperty("error_code", errorCode);
            // Provider error bodies sometimes echo bearer credentials or request contents.
            // Never log them, even when verbose payload logging is enabled.
        }
        debugLogger.event("llm.response", event);
    }

    private void logError(CallContext c, String id, int attempt, long start, long requestStart,
                          Integer status, String errorClass, String errorCode, boolean retryable) {
        if (debugLogger == null) return;
        JsonObject event = eventData(c, id, attempt, start, requestStart);
        if (status != null) event.addProperty("status", status);
        event.addProperty("error_class", errorClass);
        event.addProperty("error_code", errorCode);
        event.addProperty("retryable", retryable);
        debugLogger.event("llm.error", event);
    }

    private String safeEndpoint(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            // Keep only scheme/host/port; paths, userinfo, query and fragment can contain secrets.
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), null, null, null).toString();
        } catch (Exception ignored) {
            return "[endpoint]";
        }
    }

    private static final class DeadlineExceededException extends HttpTimeoutException {
        private DeadlineExceededException() { super("LLM task deadline exceeded"); }
    }

    private static final class ProviderStatusException extends IOException {
        private final String code;
        private final boolean transientFailure;
        private final long retryAfterMillis;
        private final int status;
        private ProviderStatusException(int status, String code, boolean transientFailure, long retryAfterMillis) {
            super("LLM HTTP " + status + ": " + code);
            this.status = status;
            this.code = code;
            this.transientFailure = transientFailure;
            this.retryAfterMillis = retryAfterMillis;
        }
    }

    private static final class TransientProviderException extends IOException {
        private final String code;
        private final long retryAfterMillis;
        private TransientProviderException(String code, long retryAfterMillis) {
            super("LLM transport: " + code);
            this.code = code;
            this.retryAfterMillis = retryAfterMillis;
        }
    }

    /** Only explicit provider/transport classifications are safe to retry. Unknown IO,
     * malformed responses, invalid authentication and permanent quota are not retried. */
    public static boolean isTransientFailure(Throwable failure) {
        return failure instanceof TransientProviderException
                || failure instanceof ProviderStatusException status && status.transientFailure;
    }

    public static long retryAfterMillis(Throwable failure) {
        if (failure instanceof ProviderStatusException status) return status.retryAfterMillis;
        if (failure instanceof TransientProviderException network) return network.retryAfterMillis;
        return 0L;
    }

    public static String safeFailureCode(Throwable failure) {
        if (failure instanceof ProviderStatusException status) return "HTTP_" + status.status + ":" + status.code;
        if (failure instanceof TransientProviderException network) return network.code;
        if (failure instanceof InvalidProviderResponseException invalid) return invalid.code;
        if (failure instanceof DeadlineExceededException) return "DEADLINE_EXCEEDED";
        return failure.getClass().getSimpleName();
    }

    private static final class InvalidProviderResponseException extends IOException {
        private final String code;
        private InvalidProviderResponseException(String code) {
            super("LLM: " + code);
            this.code = code;
        }
    }
}
