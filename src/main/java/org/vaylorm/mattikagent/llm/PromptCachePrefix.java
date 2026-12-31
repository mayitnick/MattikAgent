package org.vaylorm.mattikagent.llm;

import com.google.gson.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.TreeSet;
import org.vaylorm.mattikagent.tools.ToolRegistry;

/** Deterministic local wire prefix and non-reversible, process-local diagnostics.
 * This is not a provider cache key and does not imply a cache hit. */
public final class PromptCachePrefix {
    public static final String DYNAMIC_BOUNDARY = "\n\n=== DYNAMIC SERVER CONTEXT ===\n";
    private static final byte[] LOCAL_KEY = new byte[32];
    static { new SecureRandom().nextBytes(LOCAL_KEY); }
    private PromptCachePrefix() {}

    /** JSON object ordering is non-semantic. Preserve all array ordering and values. */
    public static JsonElement canonical(JsonElement element) {
        if (element == null || element.isJsonNull()) return JsonNull.INSTANCE;
        if (element.isJsonObject()) {
            JsonObject out = new JsonObject();
            for (String key : new TreeSet<>(element.getAsJsonObject().keySet()))
                out.add(key, canonical(element.getAsJsonObject().get(key)));
            return out;
        }
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement value : element.getAsJsonArray()) out.add(canonical(value));
            return out;
        }
        return element.deepCopy();
    }

    /** Only the first designated system core and tool definitions; never history, goal,
     * credentials, endpoint or provider payload. Hash is comparable within this JVM only. */
    public static JsonObject diagnostics(JsonArray messages, JsonArray schemas) {
        String system = "";
        if (messages != null && !messages.isEmpty() && messages.get(0).isJsonObject()) {
            JsonObject first = messages.get(0).getAsJsonObject();
            JsonElement role = first.get("role"), content = first.get("content");
            if (role != null && role.isJsonPrimitive() && "system".equals(role.getAsString())
                    && content != null && content.isJsonPrimitive() && content.getAsJsonPrimitive().isString()) {
                system = content.getAsString();
                int boundary = system.indexOf(DYNAMIC_BOUNDARY);
                if (boundary >= 0) system = system.substring(0, boundary);
            }
        }
        JsonArray schemaList = schemas == null ? new JsonArray() : schemas;
        JsonObject out = new JsonObject();
        out.addProperty("system_prefix_chars", system.length());
        out.addProperty("system_prefix_fingerprint", fingerprint(system));
        out.addProperty("tools_fingerprint", fingerprint(canonical(schemaList).toString()));
        boolean economy = false;
        for (JsonElement schema : schemaList)
            if ("discover_tools".equals(toolName(schema))) economy = true;
        JsonArray core = new JsonArray();
        for (JsonElement schema : schemaList) {
            if (economy && ToolRegistry.isKnownOptionalTool(toolName(schema))) break;
            core.add(schema);
        }
        out.addProperty("tools_core_fingerprint", fingerprint(canonical(core).toString()));
        out.addProperty("tools_prefix_count", core.size());
        return out;
    }

    private static String toolName(JsonElement schema) {
        try { return schema.getAsJsonObject().getAsJsonObject("function").get("name").getAsString(); }
        catch (RuntimeException malformed) { return ""; }
    }

    private static String fingerprint(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(LOCAL_KEY, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC unavailable", impossible);
        }
    }

    /** Distinguish missing usage from a reported zero. DeepSeek and compatible gateways
     * may report hit tokens under a provider-specific field. Reject malformed counts. */
    record CacheUsage(long tokens, String field) {}
    static CacheUsage cacheUsage(JsonObject usage, long promptTokens) {
        if (usage == null) return new CacheUsage(0, "unreported");
        JsonElement details = usage.get("prompt_tokens_details");
        if (details != null && details.isJsonObject()) {
            CacheUsage nested = readCount(details.getAsJsonObject().get("cached_tokens"),
                    "prompt_tokens_details.cached_tokens", promptTokens);
            if (nested != null) return nested;
        }
        for (String field : new String[]{"cached_tokens", "prompt_cache_hit_tokens", "cached_content_token_count"}) {
            CacheUsage value = readCount(usage.get(field), field, promptTokens);
            if (value != null) return value;
        }
        return new CacheUsage(0, "unreported");
    }

    private static CacheUsage readCount(JsonElement element, String field, long promptTokens) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) return null;
        try {
            long value = element.getAsBigDecimal().longValueExact();
            if (value < 0 || (promptTokens > 0 && value > promptTokens)) return null;
            return new CacheUsage(value, field);
        } catch (RuntimeException malformed) { return null; }
    }
}
