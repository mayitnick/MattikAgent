package org.vaylorm.mattikagent.llm;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.tools.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PromptCachePrefixTest {
    private static AgentTool tool(String name, boolean reversed) {
        return new AgentTool() {
            public String getName() { return name; }
            public String getDescription() { return "description of " + name; }
            public JsonObject getParametersSchema() {
                return JsonParser.parseString(reversed
                        ? "{\"required\":[\"a\",\"b\"],\"properties\":{\"b\":{},\"a\":{}}}"
                        : "{\"properties\":{\"a\":{},\"b\":{}},\"required\":[\"a\",\"b\"]}").getAsJsonObject();
            }
            public JsonObject execute(JsonObject arguments) { return new JsonObject(); }
        };
    }
    private static JsonArray messages(String core, String map, String goal) {
        JsonArray messages = new JsonArray();
        JsonObject system = new JsonObject(); system.addProperty("role", "system");
        system.addProperty("content", core + PromptCachePrefix.DYNAMIC_BOUNDARY + map);
        messages.add(system);
        JsonObject user = new JsonObject(); user.addProperty("role", "user"); user.addProperty("content", goal);
        messages.add(user);
        return messages;
    }
    @Test void taskAndDiscoveryPreserveCoreButPolicyAndOptionalGroupChangesAreVisible() {
        var a = new ToolRegistry(); var b = new ToolRegistry();
        for (String name : List.of("web_fetch","read_config","write_config","web_search")) a.register(tool(name,false));
        for (String name : List.of("web_search","write_config","read_config","web_fetch")) b.register(tool(name,true));
        var first = a.economyView(); var second = b.economyView();
        JsonArray core = first.getToolsSchemaJson();
        assertEquals(core.toString(),second.getToolsSchemaJson().toString());
        var base = PromptCachePrefix.diagnostics(messages("policy","map A","private request A"),core);
        assertEquals(base,PromptCachePrefix.diagnostics(messages("policy","map B","private request B"),second.getToolsSchemaJson()));
        first.restoreOptionalTools(List.of("web_search"));
        JsonArray after = first.getToolsSchemaJson();
        for(int i=0;i<core.size();i++) assertEquals(core.get(i).toString(),after.get(i).toString());
        var changed = PromptCachePrefix.diagnostics(messages("policy","new map","new task"),after);
        assertEquals(base.get("tools_core_fingerprint"),changed.get("tools_core_fingerprint"));
        assertNotEquals(base.get("tools_fingerprint"),changed.get("tools_fingerprint"));
        assertNotEquals(base.get("system_prefix_fingerprint"),PromptCachePrefix.diagnostics(messages("new policy","map","goal"),after).get("system_prefix_fingerprint"));
        assertFalse(base.toString().contains("private request"));
        assertFalse(base.toString().contains("map A"));
        assertFalse(base.toString().contains("policy"));
    }
    @Test void usageDistinguishesZeroMissingAndProviderMeasuringDifferentFields() {
        assertEquals("unreported", PromptCachePrefix.cacheUsage(new JsonObject(),100).field());
        var deepSeek = JsonParser.parseString("{\"prompt_tokens_details\":{},\"prompt_cache_hit_tokens\":42}").getAsJsonObject();
        assertEquals(42,PromptCachePrefix.cacheUsage(deepSeek,100).tokens());
        assertEquals("prompt_cache_hit_tokens",PromptCachePrefix.cacheUsage(deepSeek,100).field());
        var zero = JsonParser.parseString("{\"prompt_tokens_details\":{\"cached_tokens\":0},\"cached_tokens\":50}").getAsJsonObject();
        assertEquals(0,PromptCachePrefix.cacheUsage(zero,100).tokens());
        assertEquals("prompt_tokens_details.cached_tokens",PromptCachePrefix.cacheUsage(zero,100).field());
        var invalid = JsonParser.parseString("{\"cached_tokens\":101}").getAsJsonObject();
        assertEquals("unreported",PromptCachePrefix.cacheUsage(invalid,100).field());
    }
}
