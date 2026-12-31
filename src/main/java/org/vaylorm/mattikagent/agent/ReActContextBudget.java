package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** A final, hard serialized-character budget, independent of the pruning mode. */
public final class ReActContextBudget {
    private static final Gson GSON = new Gson();
    // Allow room for the model name, temperature, max_tokens, tool_choice and other envelope fields.
    private static final int REQUEST_METADATA_RESERVE = 512;
    private static final String TRUNCATION = "... [truncated]";
    private static final List<String> IMPORTANT_KEYS = List.of("success", "error_code", "outcome", "outcome_unknown", "status", "executed", "retryable",
            "command_status", "verification_status", "reload_observation_status", "log_capture_status", "output_captured", "validation_status",
            "runtime_status", "syntax_status", "structure_status", "semantic_verified", "write_committed", "created", "version",
            "reload_verified", "reload_status", "reload_outcome_unknown", "verified", "expected_output_observed",
            "total_matches", "total_found", "total_files", "total_lines", "lines_read", "has_more", "next_offset", "offset", "limit",
            "truncated_line_count", "replacements_count", "path", "file", "source", "error",
            "reload_receipt", "reload_command", "command", "backup_file", "reload_executed", "reload_error", "command_diagnostic", "output", "message", "truncated", "truncated_note");

    private ReActContextBudget() { }

    /**
     * Retain all system/user messages (the goal and existing checkpoints), and the newest complete
     * assistant/tool-call batch. Older complete batches may be removed; a retained batch always
     * contains every tool response for its declared IDs. Assistant arguments are never cut.
     * Includes serialized tools, JSON envelope, and a reserve for remaining request metadata.
     * An indispensable oversized message or malformed tool protocol is a clear error, not a
     * malformed/over-budget provider request. Does not mutate caller-owned messages.
     */
    public static JsonArray boundMessages(JsonArray messages, JsonArray tools, int maxPayloadChars) {
        if (messages == null) throw new IllegalArgumentException("Context messages are required");
        if (maxPayloadChars < 1) throw new IllegalArgumentException("Context budget must be positive");
        List<Group> groups = groupMessages(messages);
        JsonObject envelope = new JsonObject();
        envelope.add("messages", new JsonArray());
        if (tools != null && !tools.isEmpty()) envelope.add("tools", tools);
        long base = (long) serializedLength(envelope) + REQUEST_METADATA_RESERVE;
        if (base > maxPayloadChars) throw new IllegalArgumentException("Tool schema exceeds context budget: " + maxPayloadChars);
        long available = maxPayloadChars - base;
        long total = 0;
        for (Group group : groups) total += group.cost();
        if (total <= available) return messages.deepCopy();

        Group latestBatch = null;
        for (Group group : groups) if (group.toolBatch) latestBatch = group;
        long used = 0;
        for (Group group : groups) {
            if (group.indispensable) { group.selected = true; used += group.cost(); }
        }
        if (used > available) {
            throw new IllegalArgumentException("System/user messages exceed context budget: " + maxPayloadChars);
        }
        if (latestBatch != null) {
            if (!latestBatch.fit(available - used)) {
                throw new IllegalArgumentException("Latest complete tool-call batch cannot fit context budget without altering arguments: " + maxPayloadChars);
            }
            latestBatch.selected = true;
            used += latestBatch.cost();
        }
        // Recent complete groups are more useful than isolated old fragments.
        for (int i = groups.size() - 1; i >= 0; i--) {
            Group group = groups.get(i);
            if (group.selected) continue;
            if (!group.fit(available - used)) break;
            group.selected = true;
            used += group.cost();
        }
        JsonArray bounded = new JsonArray();
        for (Group group : groups) if (group.selected) group.messages.forEach(bounded::add);
        envelope.add("messages", bounded);
        if ((long) serializedLength(envelope) + REQUEST_METADATA_RESERVE > maxPayloadChars) {
            throw new IllegalArgumentException("Context cannot fit serialized request budget: " + maxPayloadChars);
        }
        return bounded;
    }

    /**
     * Conservative heuristic, not a provider tokenizer. ASCII prose, code punctuation,
     * and non-ASCII text have different token densities. Calibrate per run from usage.
     */
    public static long estimateTokens(JsonArray messages, JsonArray tools) {
        JsonObject envelope = new JsonObject();
        envelope.add("messages", messages);
        if (tools != null && !tools.isEmpty()) envelope.add("tools", tools);
        String json = GSON.toJson(envelope);
        long quarters = 256L * 4;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            quarters += c > 127 ? (Character.isSurrogate(c) ? 4 : 3)
                    : Character.isLetterOrDigit(c) || Character.isWhitespace(c) ? 1 : 2;
        }
        return (quarters + 3) / 4;
    }

    /** Retains protocol groups, and repeatedly checks estimated tokens after character bounding. */
    public static JsonArray boundMessages(JsonArray messages, JsonArray tools, int maxPayloadChars,
                                          int maxInputTokens, double calibration) {
        int chars = maxPayloadChars;
        JsonArray bounded;
        for (int attempt = 0; attempt < 8; attempt++) {
            bounded = boundMessages(messages, tools, chars);
            long estimated = (long)Math.ceil(estimateTokens(bounded, tools) * Math.max(1.0, calibration));
            if (estimated <= maxInputTokens) return bounded;
            JsonObject envelope = new JsonObject();
            envelope.add("messages", bounded);
            if (tools != null && !tools.isEmpty()) envelope.add("tools", tools);
            long actualChars = (long) serializedLength(envelope) + REQUEST_METADATA_RESERVE;
            long next = (long)Math.floor(actualChars * (double)maxInputTokens / estimated * 0.97);
            chars = (int)Math.max(1, Math.min(chars - 1L, next));
        }
        throw new IllegalArgumentException("Estimated input context exceeds discovered model limit");
    }

    public static long requestChars(JsonArray messages, JsonArray tools) {
        JsonObject envelope = new JsonObject();
        envelope.add("messages", messages);
        if (tools != null && !tools.isEmpty()) envelope.add("tools", tools);
        return (long) serializedLength(envelope) + REQUEST_METADATA_RESERVE;
    }
    private static List<Group> groupMessages(JsonArray source) {
        List<Group> groups = new ArrayList<>();
        for (int i = 0; i < source.size(); i++) {
            JsonObject message = asMessage(source.get(i));
            String role = string(message, "role");
            if ("tool".equals(role)) throw new IllegalArgumentException("Orphan tool response at message " + i);
            Group group = new Group("system".equals(role) || "user".equals(role) || "developer".equals(role));
            group.messages.add(message.deepCopy());
            JsonElement calls = message.get("tool_calls");
            if (calls != null && !calls.isJsonNull()) {
                if (!"assistant".equals(role) || !calls.isJsonArray()) {
                    throw new IllegalArgumentException("Invalid tool_calls at message " + i);
                }
                if (!calls.getAsJsonArray().isEmpty()) {
                    group.toolBatch = true;
                    Set<String> missing = new HashSet<>();
                    for (JsonElement call : calls.getAsJsonArray()) {
                        if (!call.isJsonObject()) throw new IllegalArgumentException("Invalid tool call record");
                        String id = string(call.getAsJsonObject(), "id");
                        if (id.isBlank() || !missing.add(id)) throw new IllegalArgumentException("Missing or duplicate tool call ID");
                    }
                    while (i + 1 < source.size() && "tool".equals(string(asMessage(source.get(i + 1)), "role"))) {
                        JsonObject toolMessage = asMessage(source.get(++i));
                        if (!missing.remove(string(toolMessage, "tool_call_id"))) {
                            throw new IllegalArgumentException("Unknown or duplicate tool response ID at message " + i);
                        }
                        group.messages.add(toolMessage.deepCopy());
                    }
                    if (!missing.isEmpty()) throw new IllegalArgumentException("Incomplete assistant tool-call batch at message " + i);
                }
            }
            groups.add(group);
        }
        return groups;
    }

    private static JsonObject asMessage(JsonElement value) {
        if (value == null || !value.isJsonObject()) throw new IllegalArgumentException("Context message must be an object");
        JsonObject object = value.getAsJsonObject();
        if (string(object, "role").isBlank()) throw new IllegalArgumentException("Context message role missing");
        return object;
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString() ? "" : element.getAsString();
    }

    private static final class Group {
        private final List<JsonObject> messages = new ArrayList<>();
        private final boolean indispensable;
        private boolean toolBatch;
        private boolean selected;

        private Group(boolean indispensable) { this.indispensable = indispensable; }
        private long cost() {
            long cost = 0;
            for (JsonObject message : messages) cost += (long) serializedLength(message) + 1; // separator
            return cost;
        }
        private boolean fit(long budget) {
            if (budget < 0) return false;
            if (cost() <= budget) return true;
            if (!toolBatch) return false;
            // Compact only tool contents, never assistant/tool-call arguments or protocol IDs.
            List<JsonObject> originals = new ArrayList<>();
            for (JsonObject item : messages) originals.add(item.deepCopy());
            int limit = (int) Math.min(Integer.MAX_VALUE, budget / Math.max(1, messages.size() - 1));
            for (; limit >= 64; limit /= 2) {
                for (int i = 1; i < messages.size(); i++) {
                    JsonObject original = originals.get(i);
                    JsonObject copy = original.deepCopy();
                    JsonElement content = original.get("content");
                    if (content != null && !content.isJsonNull()) {
                        String raw = content.isJsonPrimitive() && content.getAsJsonPrimitive().isString()
                                ? content.getAsString() : GSON.toJson(content);
                        try {
                            copy.addProperty("content", compactContent(raw, limit));
                        } catch (IllegalArgumentException e) {
                            messages.clear();
                            messages.addAll(originals);
                            return false;
                        }
                    }
                    messages.set(i, copy);
                }
                if (cost() <= budget) return true;
            }
            messages.clear();
            messages.addAll(originals);
            return false;
        }
    }

    private static String compactContent(String raw, int limit) {
        if (serializedLength(new JsonPrimitive(raw)) <= limit) return raw;
        JsonElement parsed = null;
        try { parsed = JsonParser.parseString(raw); } catch (RuntimeException ignored) { }
        if (parsed != null && parsed.isJsonObject()) {
            // Embed the result as a JSON string; escaping can expand it again in the request.
            for (int inner = limit; inner >= 64; inner /= 2) {
                try {
                    String compact = GSON.toJson(boundToolResult(parsed.getAsJsonObject(), inner));
                    if (serializedLength(new JsonPrimitive(compact)) <= limit) return compact;
                } catch (IllegalArgumentException ignored) { }
            }
            throw new IllegalArgumentException("Structured tool result cannot fit without losing protocol/status metadata");
        }
        return fitString(raw, limit).getAsString();
    }

    /**
     * Enforce the serialized JSON cap including nested arrays/objects; maintain meaningful
     * structured success/error metadata and explicitly mark truncation. Never mutates input.
     */
    public static JsonObject boundToolResult(JsonObject result, int maxChars) {
        if (result == null) throw new IllegalArgumentException("Tool result is required");
        if (maxChars < 1) throw new IllegalArgumentException("Tool result budget must be positive");
        if (serializedLength(result) <= maxChars) return result.deepCopy();
        JsonObject bounded = new JsonObject();
        bounded.addProperty("truncated", true);
        if (result.has("success")) bounded.add("success", result.get("success").deepCopy());
        // Reserve the error key even when its value is enormous. A result cannot honestly
        // claim success/error preservation if the essential envelope itself cannot fit.
        if (result.has("error")) bounded.addProperty("error", "");
        if (serializedLength(bounded) > maxChars) {
            throw new IllegalArgumentException("Tool result budget too small for essential status metadata: " + maxChars);
        }
        Set<String> keys = new LinkedHashSet<>(IMPORTANT_KEYS);
        keys.addAll(result.keySet());
        for (String key : keys) {
            if ("error".equals(key) && result.has(key)) {
                // Keep the machine-readable status ahead of potentially huge error prose.
                int room = maxChars - serializedLength(bounded) + 2;
                JsonElement error = fitValue(result.get(key), Math.max(2, Math.min(room, 1024)), 0);
                if (error != null && serializedLength(error) <= room) bounded.add(key, error);
            } else if ("logs".equals(key) && result.has(key) && result.get(key).isJsonArray()) {
                // Logs are chronological. When the result is too large, keep the newest complete lines,
                // rather than an old prefix that can omit the cause or terminal of the current error.
                JsonArray lines=result.getAsJsonArray(key), recent=new JsonArray();
                for(int i=lines.size()-1;i>=0;i--){
                    JsonArray candidate=new JsonArray(); candidate.add(lines.get(i).deepCopy());recent.forEach(candidate::add);
                    JsonObject attempt=bounded.deepCopy();attempt.add(key,candidate);
                    if(serializedLength(attempt)>maxChars)break;
                    recent=candidate;
                }
                addBounded(bounded,key,recent,maxChars,0);
            } else if (!bounded.has(key) && result.has(key)) {
                addBounded(bounded, key, result.get(key), maxChars, 0);
            }
        }
        if (serializedLength(bounded) > maxChars) throw new IllegalArgumentException("Tool result cannot fit budget: " + maxChars);
        return bounded;
    }

    private static void addBounded(JsonObject target, String key, JsonElement value, int budget, int depth) {
        long room = (long) budget - serializedLength(target) - serializedLength(new JsonPrimitive(key)) - 1 - (target.size() == 0 ? 0 : 1);
        if (room < 2) return;
        JsonElement fitted = fitValue(value, (int) Math.min(Integer.MAX_VALUE, room), depth + 1);
        if (fitted != null) target.add(key, fitted);
    }

    private static JsonElement fitValue(JsonElement value, int budget, int depth) {
        if (value == null) value = JsonNull.INSTANCE;
        if (budget < 1) return null;
        if (depth > 12) return budget >= 4 ? JsonNull.INSTANCE : null;
        if (serializedLength(value) <= budget) return value.deepCopy();
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) return budget >= 2 ? fitString(value.getAsString(), budget) : null;
        if (value.isJsonObject() && budget >= 2) {
            JsonObject fitted = new JsonObject();
            for (String key : value.getAsJsonObject().keySet()) {
                addBounded(fitted, key, value.getAsJsonObject().get(key), budget, depth);
                if (serializedLength(fitted) >= budget - 2) break;
            }
            return fitted;
        }
        if (value.isJsonArray() && budget >= 2) {
            JsonArray fitted = new JsonArray();
            int used = 2;
            for (JsonElement item : value.getAsJsonArray()) {
                int sep = fitted.isEmpty() ? 0 : 1;
                JsonElement part = fitValue(item, budget - used - sep, depth + 1);
                if (part == null) break;
                fitted.add(part);
                used += sep + serializedLength(part);
                if (used >= budget - 2) break;
            }
            return fitted;
        }
        return null;
    }

    private static JsonPrimitive fitString(String raw, int budget) {
        if (serializedLength(new JsonPrimitive(raw)) <= budget) return new JsonPrimitive(raw);
        String suffix = serializedLength(new JsonPrimitive(TRUNCATION)) <= budget ? TRUNCATION : "";
        int low = 0;
        int high = Math.min(raw.length(), budget);
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (serializedLength(new JsonPrimitive(raw.substring(0, mid) + suffix)) <= budget) low = mid;
            else high = mid - 1;
        }
        if (low > 0 && low < raw.length() && Character.isHighSurrogate(raw.charAt(low - 1))) low--;
        return new JsonPrimitive(raw.substring(0, low) + suffix);
    }

    private static int serializedLength(JsonElement element) { return GSON.toJson(element).length(); }
}