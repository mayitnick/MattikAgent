package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReActContextBudgetTest {
    private static final Gson GSON = new Gson();

    @Test
    void boundedCopyRetainsEverythingWhenItFits() {
        JsonArray input = new JsonArray();
        input.add(message("system", "Keep this"));
        input.add(message("user", "Actual goal"));
        addToolBatch(input, "call-a", "tiny", "tiny");
        JsonArray out = ReActContextBudget.boundMessages(input, new JsonArray(), 4096);
        assertEquals(input, out);
        assertNotSame(input, out);
        out.get(0).getAsJsonObject().addProperty("content", "modified");
        assertEquals("Keep this", input.get(0).getAsJsonObject().get("content").getAsString());
    }

    @Test
    void retainsGoalAndNewestWholeToolBatchAndDropsOversizedOldBatch() {
        JsonArray input = new JsonArray();
        input.add(message("system", "Keep this"));
        input.add(message("user", "Actual goal"));
        addToolBatch(input, "old-call", "X".repeat(8000), "old result");
        input.add(message("user", "Continue"));
        addToolBatch(input, "new-call", "short arg", "new result".repeat(1000));
        JsonArray tools = new JsonArray();
        JsonObject schema = new JsonObject();
        schema.addProperty("description", "schema".repeat(200));
        tools.add(schema);
        JsonArray out = ReActContextBudget.boundMessages(input, tools, 4096);
        assertTrue(GSON.toJson(out).contains("Actual goal"));
        assertTrue(GSON.toJson(out).contains("Continue"));
        assertFalse(GSON.toJson(out).contains("old-call"));
        assertTrue(GSON.toJson(out).contains("short arg"));
        assertEquals("new-call", out.get(out.size() - 1).getAsJsonObject().get("tool_call_id").getAsString());
        JsonObject assistant = out.get(out.size() - 2).getAsJsonObject();
        assertEquals("new-call", assistant.getAsJsonArray("tool_calls").get(0).getAsJsonObject().get("id").getAsString());
        JsonObject result = JsonParser.parseString(out.get(out.size() - 1).getAsJsonObject().get("content").getAsString()).getAsJsonObject();
        assertTrue(result.get("success").getAsBoolean());
        assertTrue(result.get("truncated").getAsBoolean());
        assertTrue(GSON.toJson(out).length() + GSON.toJson(tools).length() + 512 < 4096);
        assertTrue(GSON.toJson(input).contains("old-call"));
    }

    @Test
    void giantNestedResultRespectsEscapedSerializedCapAndEssentialStatus() {
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.addProperty("error", "actual failure");
        result.addProperty("path", "plugins/example/config.yml");
        result.addProperty("total_matches", 99);
        JsonArray values = new JsonArray();
        JsonObject item = new JsonObject();
        item.addProperty("content", "<\"\\\n".repeat(10000));
        values.add(item);
        result.add("matches", values);
        JsonObject bounded = ReActContextBudget.boundToolResult(result, 400);
        assertFalse(bounded.get("success").getAsBoolean());
        assertEquals("actual failure", bounded.get("error").getAsString());
        assertEquals("plugins/example/config.yml", bounded.get("path").getAsString());
        assertEquals(99, bounded.get("total_matches").getAsInt());
        assertTrue(bounded.get("truncated").getAsBoolean());
        assertTrue(GSON.toJson(bounded).length() <= 400);
        assertTrue(GSON.toJson(result).length() > 400);
    }

    @Test
    void boundedCommandKeepsStatusAndCurrentReadCoverageBeforeLargeProse() {
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("error", "large diagnostic ".repeat(2000));
        result.addProperty("command_status", "DISPATCHED_UNVERIFIED");
        result.addProperty("verification_status", "UNVERIFIED");
        result.addProperty("reload_observation_status", "OBSERVATION_INCOMPLETE");
        result.addProperty("output_captured", false);
        result.addProperty("offset", 1);
        result.addProperty("limit", 20);
        result.addProperty("lines_read", 18);
        result.addProperty("has_more", true);
        result.addProperty("version", "sha256:" + "a".repeat(64));
        result.addProperty("path", "plugins/Skript/scripts/report.sk");
        JsonObject bounded = ReActContextBudget.boundToolResult(result, 600);
        assertEquals("DISPATCHED_UNVERIFIED", bounded.get("command_status").getAsString());
        assertEquals("UNVERIFIED", bounded.get("verification_status").getAsString());
        assertEquals("OBSERVATION_INCOMPLETE", bounded.get("reload_observation_status").getAsString());
        assertFalse(bounded.get("output_captured").getAsBoolean());
        assertEquals(20, bounded.get("limit").getAsInt());
        assertEquals(18, bounded.get("lines_read").getAsInt());
        assertEquals(result.get("version"), bounded.get("version"));
        assertTrue(bounded.get("truncated").getAsBoolean());
        assertTrue(GSON.toJson(bounded).length() <= 600);
    }

    @Test
    void hugeIndispensableUserAndToolSchemaAreNotSilentlyDropped() {
        JsonArray input = new JsonArray();
        input.add(message("system", "required"));
        input.add(message("user", "Original goal".repeat(1000)));
        assertThrows(IllegalArgumentException.class, () -> ReActContextBudget.boundMessages(input, null, 1000));
        JsonArray schema = new JsonArray();
        schema.add(message("function", "huge".repeat(1000)));
        assertThrows(IllegalArgumentException.class, () -> ReActContextBudget.boundMessages(input, schema, 1000));
    }

    @Test
    void newestBatchWithHugeArgumentsFailsRatherThanClippingArguments() {
        JsonArray input = new JsonArray();
        input.add(message("user", "goal"));
        addToolBatch(input, "call", "X".repeat(5000), "result");
        assertThrows(IllegalArgumentException.class, () -> ReActContextBudget.boundMessages(input, null, 1500));
    }

    @Test
    void rejectsOrphanAndIncompleteAssistantToolBatches() {
        JsonArray input = new JsonArray();
        input.add(message("user", "goal"));
        addToolBatch(input, "call", "arg", "result");
        JsonArray missing = input.deepCopy();
        missing.remove(missing.size() - 1);
        assertThrows(IllegalArgumentException.class, () -> ReActContextBudget.boundMessages(missing, null, 4096));
        JsonArray orphan = input.deepCopy();
        orphan.remove(1);
        assertThrows(IllegalArgumentException.class, () -> ReActContextBudget.boundMessages(orphan, null, 4096));
        JsonArray wrongId = input.deepCopy();
        wrongId.get(2).getAsJsonObject().addProperty("tool_call_id", "wrong");
        assertThrows(IllegalArgumentException.class, () -> ReActContextBudget.boundMessages(wrongId, null, 4096));
    }

    private static JsonObject message(String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    private static void addToolBatch(JsonArray input, String id, String arg, String value) {
        JsonObject assistant = message("assistant", "");
        JsonArray calls = new JsonArray();
        JsonObject call = new JsonObject();
        call.addProperty("id", id);
        call.addProperty("type", "function");
        JsonObject function = new JsonObject();
        function.addProperty("name", "read_config");
        JsonObject arguments = new JsonObject();
        arguments.addProperty("path", arg);
        function.addProperty("arguments", GSON.toJson(arguments));
        call.add("function", function);
        calls.add(call);
        assistant.add("tool_calls", calls);
        input.add(assistant);
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("content", value);
        JsonObject tool = message("tool", GSON.toJson(result));
        tool.addProperty("tool_call_id", id);
        input.add(tool);
    }
}