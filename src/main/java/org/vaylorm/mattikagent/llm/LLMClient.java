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
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Чистый высокопроизводительный клиент к OpenAI-совместимому API на базе Java 21 HttpClient.
 * Совместим с Antigravity Manager, Gemini, OpenAI, Groq, OpenRouter, DeepSeek.
 */
public class LLMClient {

    private final HttpClient httpClient;
    private final AgentConfig config;
    private final Logger logger;
    private final AgentDebugLogger debugLogger;
    private final Gson gson = new Gson();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Void>> inFlight =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final Pattern COOLDOWN_PATTERN = Pattern.compile("(?:cooldown\\s+wait|wait|retry\\s+after)\\s+(\\d+)s?", Pattern.CASE_INSENSITIVE);

    public LLMClient(AgentConfig config, Logger logger) {
        this(config, logger, null);
    }

    public LLMClient(AgentConfig config, Logger logger, AgentDebugLogger debugLogger) {
        this.config = config;
        this.logger = logger;
        this.debugLogger = debugLogger;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public LLMResponse chat(JsonArray messages, JsonArray tools) throws IOException, InterruptedException {
        return chat(messages, tools, "auto", null);
    }

    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice) throws IOException, InterruptedException {
        return chat(messages, tools, toolChoice, null);
    }

    /**
     * @param cancelSignal если не null и будет выставлен в true во время ожидания,
     *                     текущий HTTP-запрос будет прерван.
     */
    public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice,
                            java.util.concurrent.atomic.AtomicBoolean cancelSignal) throws IOException, InterruptedException {
        String base = config.getLlmBaseUrl().replaceAll("/+$", "");
        String endpoint = base.endsWith("/chat/completions") ? base : base + "/chat/completions";

        JsonObject body = new JsonObject();
        body.addProperty("model", config.getLlmModel());
        body.add("messages", messages);
        body.addProperty("temperature", config.getLlmTemperature());
        body.addProperty("max_tokens", config.getLlmMaxTokens());

        if (tools != null && !tools.isEmpty()) {
            body.add("tools", tools);
            body.addProperty("tool_choice", (toolChoice == null || toolChoice.isBlank()) ? "auto" : toolChoice);
        }

        String requestJson = gson.toJson(body);
        String requestId = UUID.randomUUID().toString();
        long requestStartedAt = System.currentTimeMillis();

        if (debugLogger != null) {
            JsonObject reqLog = new JsonObject();
            reqLog.addProperty("request_id", requestId);
            reqLog.addProperty("endpoint", safeEndpoint(endpoint));
            reqLog.addProperty("model", config.getLlmModel());
            reqLog.addProperty("message_count", messages.size());
            reqLog.addProperty("tool_count", tools == null ? 0 : tools.size());
            reqLog.addProperty("request_chars", requestJson.length());

            // По умолчанию пишем в debug-лог только метаданные (без содержимого сообщений),
            // чтобы не сохранять в файл полные запросы, файлы и логи сервера.
            if (config.isDebugLogPayloads()) {
                JsonObject loggedBody = new JsonObject();
                loggedBody.addProperty("model", config.getLlmModel());
                loggedBody.add("messages", messages.deepCopy());
                loggedBody.addProperty("temperature", config.getLlmTemperature());
                loggedBody.addProperty("max_tokens", config.getLlmMaxTokens());
                if (tools != null && !tools.isEmpty()) {
                    JsonArray toolNames = new JsonArray();
                    for (JsonElement t : tools) {
                        if (t.isJsonObject() && t.getAsJsonObject().has("function")) {
                            JsonObject fn = t.getAsJsonObject().getAsJsonObject("function");
                            if (fn.has("name")) toolNames.add(fn.get("name").getAsString());
                        }
                    }
                    loggedBody.add("tool_names", toolNames);
                    loggedBody.addProperty("tool_choice", (toolChoice == null || toolChoice.isBlank()) ? "auto" : toolChoice);
                }
                reqLog.add("request_body", loggedBody);
            }
            debugLogger.event("llm.request", reqLog);
        }

        int maxRetries = 3;
        int timeoutSec = Math.max(30, config.getLlmTimeoutSeconds());
        Exception lastException = null;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            if (cancelSignal != null && cancelSignal.get()) {
                throw new InterruptedException("Запрос LLM отменён");
            }
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + config.getLlmApiKey())
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                        .build();

                HttpResponse<String> response = sendCancellable(request, cancelSignal);
                int status = response.statusCode();
                String respBody = response.body() != null ? response.body() : "";
                long duration = System.currentTimeMillis() - requestStartedAt;

                if (debugLogger != null) {
                    JsonObject respLog = new JsonObject();
                    respLog.addProperty("request_id", requestId);
                    respLog.addProperty("status", status);
                    respLog.addProperty("duration_ms", duration);
                    respLog.addProperty("response_chars", respBody.length());
                    // Содержимое ответа пишем только при явно включённом debug-режиме
                    if (config.isDebugLogPayloads()) {
                        respLog.addProperty("response_body", respBody);
                    }
                    debugLogger.event("llm.response", respLog);
                }

                // 2xx Успех
                if (status >= 200 && status < 300) {
                    JsonObject responseJson = JsonParser.parseString(respBody).getAsJsonObject();
                    return LLMResponse.fromJson(responseJson);
                }

                // Обработка повторных попыток (429, 500, 502, 503, 504)
                boolean is429 = status == 429 || respBody.contains("RESOURCE_EXHAUSTED") || respBody.contains("rate_limit");
                boolean isServerErr = status >= 500;
                long explicitCooldownMs = parseCooldownSeconds(respBody);

                if ((is429 || isServerErr) && attempt < maxRetries) {
                    long sleepMs;
                    if (explicitCooldownMs > 0) {
                        sleepMs = explicitCooldownMs + 1500L;
                        logger.warning(String.format("[LLMClient] ⏳ Кулдаун шлюза. Ожидание %.1fс перед попыткой %d/%d...",
                                sleepMs / 1000.0, attempt + 1, maxRetries));
                    } else if (is429) {
                        Optional<String> retryHeader = response.headers().firstValue("Retry-After");
                        if (retryHeader.isPresent()) {
                            try {
                                long retrySec = Long.parseLong(retryHeader.get().trim());
                                sleepMs = Math.max(2000L, retrySec * 1000L);
                            } catch (Exception ignored) {
                                sleepMs = attempt * 3000L;
                            }
                        } else {
                            sleepMs = attempt * 3000L;
                        }
                        logger.warning(String.format("[LLMClient] ⏳ Лимит запросов (429). Пауза %.1fс перед попыткой %d/%d...",
                                sleepMs / 1000.0, attempt + 1, maxRetries));
                    } else {
                        sleepMs = attempt * 2500L;
                        logger.warning(String.format("[LLMClient] ⚠️ Ошибка сервера HTTP %d. Повтор через %.1fс...",
                                status, sleepMs / 1000.0));
                    }

                    Thread.sleep(sleepMs);
                    continue;
                }

                // Неисправимая ошибка (например 400, 401, 403, 404)
                String errorDetail = extractErrorMessage(respBody, status);
                throw new IOException("Шлюз LLM вернул HTTP " + status + ": " + errorDetail);

            } catch (java.net.http.HttpTimeoutException e) {
                lastException = e;
                logger.warning("[LLMClient] Таймаут ответа (" + timeoutSec + "с) на попытке " + attempt + "/" + maxRetries);
                if (attempt < maxRetries) {
                    Thread.sleep(attempt * 2000L);
                }
            } catch (RuntimeException e) {
                if (e.getMessage() != null && e.getMessage().startsWith("API Error")) {
                    throw new IOException(e.getMessage(), e);
                }
                throw e;
            } catch (IOException e) {
                lastException = e;
                if (e.getMessage() != null && (e.getMessage().startsWith("Шлюз LLM вернул HTTP") || e.getMessage().startsWith("API Error"))) {
                    throw e; // Не ретраим явные клиентские ошибки 4xx и ошибки квот API
                }
                logger.warning("[LLMClient] Ошибка сети (" + e.getMessage() + ") на попытке " + attempt + "/" + maxRetries);
                if (attempt < maxRetries) {
                    Thread.sleep(attempt * 2000L);
                }
            }
        }

        String msg = lastException != null ? lastException.getMessage() : "неизвестная ошибка";
        throw new IOException("Не удалось получить ответ от модели (" + config.getLlmModel() + "): " + msg, lastException);
    }

    /**
     * Отправляет запрос асинхронно, чтобы иметь возможность прервать его по сигналу отмены
     * (синхронный send() не реагирует на флаг до таймаута).
     */
    private HttpResponse<String> sendCancellable(HttpRequest request,
                                                 java.util.concurrent.atomic.AtomicBoolean cancelSignal)
            throws IOException, InterruptedException {
        java.util.concurrent.CompletableFuture<HttpResponse<String>> future =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        String key = UUID.randomUUID().toString();
        inFlight.put(key, future.thenApply(r -> null));
        try {
            while (true) {
                if (cancelSignal != null && cancelSignal.get()) {
                    future.cancel(true);
                    throw new InterruptedException("Запрос LLM отменён");
                }
                try {
                    return future.get(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // продолжаем ждать, проверяя сигнал отмены
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof IOException io) throw io;
                    if (cause instanceof RuntimeException re) throw re;
                    throw new IOException("Ошибка HTTP-запроса: " + cause.getMessage(), cause);
                }
            }
        } finally {
            inFlight.remove(key);
        }
    }

    /** Прерывает все текущие HTTP-вызовы (например, при выключении плагина). */
    public void cancelAll() {
        for (java.util.concurrent.CompletableFuture<Void> f : inFlight.values()) {
            f.cancel(true);
        }
        inFlight.clear();
    }

    private String extractErrorMessage(String body, int status) {
        if (body == null || body.isBlank()) {
            return "Статус " + status;
        }
        try {
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            if (json.has("error")) {
                JsonElement err = json.get("error");
                if (err.isJsonObject() && err.getAsJsonObject().has("message")) {
                    return err.getAsJsonObject().get("message").getAsString();
                } else if (err.isJsonPrimitive()) {
                    return err.getAsString();
                }
            }
            if (json.has("message")) {
                return json.get("message").getAsString();
            }
        } catch (Exception ignored) {}
        return body.length() > 300 ? body.substring(0, 300) + "..." : body;
    }

    private long parseCooldownSeconds(String body) {
        if (body == null || body.isBlank()) return 0;
        Matcher m = COOLDOWN_PATTERN.matcher(body);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(1)) * 1000L;
            } catch (Exception ignored) {}
        }
        return 0;
    }

    private String safeEndpoint(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null).toString();
        } catch (Exception ignored) {
            return "[endpoint]";
        }
    }
}
