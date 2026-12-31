package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Validates an entire provider tool-call group before dispatch and coordinates batches globally.
 * Unknown or potentially mutating tools run exclusively, in provider order; only explicitly
 * identified pure reads may overlap. The lock is deliberately process-wide because console
 * commands/reloads cannot reliably be assigned a single filesystem target.
 */
public final class ToolBatchExecutor {
    private static final Gson STRICT_JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final Set<String> PURE_READS = Set.of(
            "read_config", "list_directory", "grep_files", "search_files", "inspect_archive",
            "get_server_logs", "get_server_stats", "load_skill", "find_skills", "search_docs", "open_docs",
            "web_search", "web_open", "web_fetch", "validate_artifact", "list_plugin_jars", "list_jar_classes", "inspect_jar_class", "discover_tools", "inspect_ei_access");
    private static final Set<String> PATH_ALIAS_TOOLS = Set.of(
            "read_config", "list_directory", "search_files", "edit_file", "write_config",
            "delete_file", "rollback_file", "patch_yaml_config", "validate_artifact");
    private static final List<String> PATH_ALIASES = List.of(
            "path", "file_path", "filePath", "file", "filepath", "target_path", "targetPath", "target");
    private static final int READ_PARALLELISM = 4;
    private static final ReentrantReadWriteLock BATCH_LOCK = new ReentrantReadWriteLock(true);
    private static final Semaphore READ_PERMITS = new Semaphore(READ_PARALLELISM, true);
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    private static final ThreadPoolExecutor READ_EXECUTOR = createReadExecutor();

    private ToolBatchExecutor() {}

    private static ThreadPoolExecutor createReadExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                READ_PARALLELISM, READ_PARALLELISM, 10L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64), runnable -> {
                    Thread thread = new Thread(runnable, "MattikAgent-ReadBatch-" + THREAD_SEQUENCE.incrementAndGet());
                    thread.setDaemon(true);
                    // Do not pin a plugin classloader in an idle worker after reload.
                    thread.setContextClassLoader(ClassLoader.getSystemClassLoader());
                    return thread;
                }, new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * Returns null on success, otherwise a bounded diagnostic without model arguments or raw IDs.
     * The caller must not append the rejected assistant/tool group to provider history or execute
     * any of its calls. In particular a length-truncated response is rejected even if its first
     * calls happen to be syntactically valid.
     */
    public static String validate(List<LLMResponse.ToolCall> calls, String finishReason,
                                  ToolRegistry registry, int maxArgumentChars) {
        if ("length".equalsIgnoreCase(finishReason)) {
            return "TRUNCATED_RESPONSE: provider hit its output limit; regenerate a complete, smaller tool batch.";
        }
        Objects.requireNonNull(registry, "registry");
        if (calls == null) return "INVALID_BATCH: missing tool calls.";
        // A syntactically completed argument string is not proof of a completed provider turn.
        // Chat Completions explicitly signals native tool calls using finish_reason=tool_calls.
        // In particular, do NOT treat stop as compatible: LLMResponse also uses stop for a missing
        // or null finish reason, and a guessed default must never authorize a server mutation.
        if (!calls.isEmpty() && !"tool_calls".equals(finishReason)) {
            if ("content_filter".equalsIgnoreCase(finishReason)) {
                return "CONTENT_FILTERED_RESPONSE: provider filtered the response; no tool call was executed.";
            }
            // Never quote an arbitrary vendor finish reason, which could contain private data.
            return "UNCONFIRMED_TOOL_BATCH: provider did not explicitly finish with tool_calls; no tool call was executed.";
        }
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < calls.size(); i++) {
            LLMResponse.ToolCall call = calls.get(i);
            String position = "call #" + (i + 1);
            if (call == null || call.id() == null || call.id().isBlank() || !ids.add(call.id())) {
                return "INVALID_CALL_ID: missing or duplicate identifier in " + position + ".";
            }
            AgentTool tool = call.name() == null ? null : registry.get(call.name());
            if (tool == null) return "UNKNOWN_TOOL: " + position + " is not registered.";
            String label = position + " (" + tool.getName() + ")";
            String raw = call.argumentsJson();
            if (raw == null || raw.isBlank()) return "INVALID_ARGUMENT_JSON: " + label + " requires a JSON object.";
            // Bound before parsing, also checking the compact form used by the dispatcher.
            if (maxArgumentChars < 0 || raw.length() > maxArgumentChars) {
                return "ARGUMENTS_TOO_LARGE: " + label + " exceeds the argument limit of " + maxArgumentChars + " characters.";
            }
            final JsonElement parsed;
            try {
                parsed = STRICT_JSON.fromJson(raw, JsonElement.class);
            } catch (RuntimeException e) {
                return "INVALID_ARGUMENT_JSON: " + label + " contains incomplete or invalid JSON.";
            }
            if (parsed == null || !parsed.isJsonObject()) {
                return "INVALID_ARGUMENT_JSON: " + label + " requires a JSON object.";
            }
            JsonObject args = parsed.getAsJsonObject();
            if (args.toString().length() > maxArgumentChars) {
                return "ARGUMENTS_TOO_LARGE: " + label + " exceeds the argument limit of " + maxArgumentChars + " characters.";
            }
            JsonObject schema = tool.getParametersSchema();
            if (schema == null) continue;
            JsonObject properties = schema.has("properties") && schema.get("properties").isJsonObject()
                    ? schema.getAsJsonObject("properties") : new JsonObject();
            Set<String> requiredFields = new HashSet<>();
            JsonArray requiredArray = schema.has("required") && schema.get("required").isJsonArray()
                    ? schema.getAsJsonArray("required") : new JsonArray();
            for (JsonElement required : requiredArray) {
                String field = required.getAsString();
                requiredFields.add(field);
                JsonElement value = requiredValue(tool.getName(), field, args);
                JsonObject property = properties.has(field) && properties.get(field).isJsonObject()
                        ? properties.getAsJsonObject(field) : new JsonObject();
                if (!validRequiredValue(tool.getName(), field, value, property)) {
                    return "MISSING_OR_INVALID_REQUIRED_FIELD: " + label + " requires valid field '" + field + "'.";
                }
            }
            // Optional declared fields are also part of a valid batch. Reject bad types
            // before a preceding valid file mutation can execute.
            for (var entry : properties.entrySet()) {
                String field = entry.getKey();
                if (requiredFields.contains(field) || !args.has(field) || !entry.getValue().isJsonObject()) continue;
                JsonElement value = args.get(field);
                JsonObject property = entry.getValue().getAsJsonObject();
                if (!validOptionalValue(field, value, property)) {
                    return "INVALID_OPTIONAL_FIELD: " + label + " has invalid field '" + field + "'.";
                }
            }
        }
        return null;
    }

    private static JsonElement requiredValue(String tool, String field, JsonObject args) {
        // Match only aliases actually accepted by the corresponding tool implementation.
        List<String> aliases = List.of(field);
        boolean skipBlank = false;
        if ("path".equals(field) && PATH_ALIAS_TOOLS.contains(tool)) {
            aliases = PATH_ALIASES;
            skipBlank = true;
        } else if ("inspect_archive".equals(tool) && "archive_path".equals(field)) {
            aliases = List.of("archive_path", "archivePath", "archive", "path", "file_path", "file");
            skipBlank = true;
        } else if ("edit_file".equals(tool) && "old_text".equals(field)) {
            aliases = List.of("old_text", "oldText", "old_string", "oldString", "search", "find", "target");
        } else if ("edit_file".equals(tool) && "new_text".equals(field)) {
            aliases = List.of("new_text", "newText", "new_string", "newString", "replace", "replacement", "content");
        } else if ("write_config".equals(tool) && "content".equals(field)) {
            aliases = List.of("content", "text", "body", "data");
        } else if (("load_skill".equals(tool) || "save_skill".equals(tool)) && "name".equals(field)) {
            aliases = List.of("name", "skill_name", "skill", "id");
        } else if ("save_skill".equals(tool) && "description".equals(field)) {
            aliases = List.of("description", "desc", "summary");
        } else if ("save_skill".equals(tool) && "content".equals(field)) {
            aliases = List.of("content", "text", "guide", "recipe", "body");
        }
        for (String alias : aliases) {
            JsonElement value = args.get(alias);
            if (value == null || value.isJsonNull()) continue;
            if (skipBlank && value.isJsonPrimitive() && value.getAsString().isBlank()) continue;
            return value;
        }
        // Explicit null is meaningful to patch_yaml_config (remove this YAML key), unlike
        // a missing required value. That tool also deliberately supports objects/arrays.
        if ("patch_yaml_config".equals(tool) && "value".equals(field)) return args.get("value");
        return null;
    }

    private static boolean validRequiredValue(String tool, String field, JsonElement value, JsonObject property) {
        if (value == null) return false;
        if ("patch_yaml_config".equals(tool) && "value".equals(field)) return true;
        if (value.isJsonNull()) return false;
        String type = property.has("type") && property.get("type").isJsonPrimitive()
                ? property.get("type").getAsString() : "";
        switch (type) {
            case "string":
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return false;
                // An empty replacement or complete file body is deliberately supported.
                if ("new_text".equals(field) || ("write_config".equals(tool) && "content".equals(field))) return true;
                if ("old_text".equals(field)) return !value.getAsString().isEmpty();
                return !value.getAsString().isBlank();
            case "boolean": return value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
            case "number": return value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
            case "integer":
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return false;
                try { return value.getAsBigDecimal().stripTrailingZeros().scale() <= 0; }
                catch (RuntimeException e) { return false; }
            case "object": return value.isJsonObject();
            case "array": return value.isJsonArray();
            default: return true;
        }
    }

    private static boolean validOptionalValue(String field, JsonElement value, JsonObject property) {
        if (value == null || value.isJsonNull()) {
            return "reload_command".equals(field) || "expected_version".equals(field);
        }
        if ("string".equals(property.has("type") ? property.get("type").getAsString() : "")) {
            return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
        }
        return validRequiredValue("", field, value, property);
    }

    /**
     * Executes a previously validated group. Returns completed results in original call order;
     * when cancellation prevents dispatch, this list is shorter than the group. The caller must
     * not send partial tool-result groups back to the model. Already running calls may finish.
     * Thread interruption propagates as CancellationException (with interrupted status restored).
     */
    public static <T> List<T> execute(List<LLMResponse.ToolCall> calls,
                                      Function<LLMResponse.ToolCall, T> runner, BooleanSupplier cancelled) {
        Objects.requireNonNull(calls, "calls");
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(cancelled, "cancelled");
        if (calls.isEmpty() || cancelled.getAsBoolean()) return List.of();
        // A mixed group holds a write lock for its whole duration: no other group's reads or
        // writes can observe intermediate state; ordering within mixed groups is preserved.
        boolean readOnly = calls.stream().allMatch(call -> PURE_READS.contains(call.name()));
        Lock lock = readOnly ? BATCH_LOCK.readLock() : BATCH_LOCK.writeLock();
        if (!acquire(lock, cancelled)) return List.of();
        try {
            if (cancelled.getAsBoolean()) return List.of();
            if (readOnly) return executeReads(calls, runner, cancelled);
            List<T> results = new ArrayList<>(calls.size());
            for (LLMResponse.ToolCall call : calls) {
                if (cancelled.getAsBoolean()) break;
                results.add(runner.apply(call));
            }
            return results;
        } finally {
            lock.unlock();
        }
    }

    private record ReadResult<T>(boolean completed, T value) {}

    private static <T> List<T> executeReads(List<LLMResponse.ToolCall> calls,
                                             Function<LLMResponse.ToolCall, T> runner, BooleanSupplier cancelled) {
        List<CompletableFuture<ReadResult<T>>> futures = new ArrayList<>(calls.size());
        for (LLMResponse.ToolCall call : calls) {
            if (cancelled.getAsBoolean()) break;
            futures.add(CompletableFuture.supplyAsync(() -> {
                if (!acquireReadPermit(cancelled)) return new ReadResult<>(false, null);
                try {
                    if (cancelled.getAsBoolean()) return new ReadResult<>(false, null);
                    return new ReadResult<>(true, runner.apply(call));
                } finally {
                    READ_PERMITS.release();
                }
            }, READ_EXECUTOR));
        }
        // Wait for every submitted read before releasing the group lock, even if a runner fails.
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        List<T> results = new ArrayList<>(futures.size());
        for (CompletableFuture<ReadResult<T>> future : futures) {
            ReadResult<T> result = future.join();
            if (result.completed()) results.add(result.value());
        }
        return results;
    }

    private static boolean acquire(Lock lock, BooleanSupplier cancelled) {
        try {
            while (!cancelled.getAsBoolean()) {
                if (lock.tryLock(50L, TimeUnit.MILLISECONDS)) {
                    if (!cancelled.getAsBoolean()) return true;
                    lock.unlock();
                    return false;
                }
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Interrupted while waiting for tool batch lock");
        }
    }

    private static boolean acquireReadPermit(BooleanSupplier cancelled) {
        try {
            while (!cancelled.getAsBoolean()) {
                if (READ_PERMITS.tryAcquire(50L, TimeUnit.MILLISECONDS)) return true;
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Interrupted while waiting for read capacity");
        }
    }
}