package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.skills.SkillManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EconomyContextAndLoopTest {
    @TempDir Path temp;

    @Test void sparseRepeatedSearchesCannotHideBeyondSlidingWindow() {
        var guard = new ReActProgressGuard();
        JsonObject repeated = args("path", "plugins/Skript/scripts");
        JsonObject observation = result("same source line");
        for (int repeat = 0; repeat < 3; repeat++) {
            assertFalse(guard.record("grep_files", repeated, observation, true).stop());
            for (int i = 0; i < 30; i++) {
                assertFalse(guard.record("read_config", args("path", "file-" + repeat + "-" + i), result("new"), true).stop());
            }
        }
        assertTrue(guard.record("grep_files", repeated, observation, true).stop());
        assertTrue(guard.beforeCall("search_files", args("path", "other")).stop());
        assertTrue(guard.beforeCall("search_files", args("path", "other")).block());
        guard.acknowledgeReplan();
        assertFalse(guard.beforeCall("search_files", args("path", "other")).block());
    }

    @Test void newTimestampsAndChangingTailLengthDoNotProveNewDiagnosticFacts() {
        var guard = new ReActProgressGuard();
        for (int i = 0; i < 4; i++) {
            JsonObject input = args("query", i % 2 == 0 ? "getAmount" : "GETAMOUNT");
            input.addProperty("lines", 50 + i);
            JsonObject observation = logs("[12:00:0" + i + "] [Server thread/WARN]: Script getAmount failed");
            var decision = guard.record("get_server_logs", input, observation, true);
            assertEquals(i == 3, decision.stop());
            if (i == 1) assertTrue(decision.hasHint(), "offer recovery before a hard stop");
        }
        assertEquals(1, guard.progressVersion(), "timestamps did not produce new evidence");
    }

    @Test void changingActualLogMessagesAllowLongInvestigations() {
        var guard = new ReActProgressGuard();
        for (int i = 0; i < 1000; i++) {
            assertFalse(guard.record("get_server_logs", args("query", "error"),
                    logs("[12:01:00] Error: distinct plugin fault " + i), true).stop());
        }
    }

    @Test void distinctArchivedFilesWithSameMessageAreLegitimateEvidence() {
        var guard = new ReActProgressGuard();
        for (int i = 0; i < 40; i++) {
            assertFalse(guard.record("get_server_logs", args("log_file", "archive-" + i + ".log.gz"),
                    logs("[12:00:00] Error: same class"), true).stop());
        }
    }

    @Test void numerousDistinctReadAndWriteStepsAreAllowedWithoutGlobalCap() {
        var guard = new ReActProgressGuard();
        for (int i = 0; i < 2000; i++) {
            String target = "plugins/languages/" + i + ".yml";
            assertFalse(guard.record("read_config", args("path", target), result("original"), true).stop());
            JsonObject write = result("translation");
            write.addProperty("write_committed", true);
            assertFalse(guard.record("edit_file", args("path", target), write, true).stop());
            assertFalse(guard.record("read_config", args("path", target), result("translated"), true).stop());
        }
    }

    @Test void differentUnverifiedDispatchesDoNotResetReadLoopHistory() {
        var guard = new ReActProgressGuard();
        for (int i = 0; i < 4; i++) {
            assertFalse(guard.record("execute_command", args("command", "sk reload script-" + i),
                    result("command sent"), true).stop());
            var d = guard.record("get_server_logs", args("query", "error"), logs("[00:00:0" + i + "] error"), true);
            assertEquals(i == 3, d.stop());
        }
        // A replan may not clear uncertain mutation protection.
        var unknown = new ReActProgressGuard();
        JsonObject call = args("command", "some mutation");
        JsonObject receipt = result("outcome unknown"); receipt.addProperty("outcome_unknown", true);
        unknown.record("execute_command", call, receipt, false);
        unknown.acknowledgeReplan();
        assertTrue(unknown.beforeCall("execute_command", call).block());
    }

    @Test void changingActualFileAndVersionDoesNotCountAsIdenticalRepeat() {
        var guard = new ReActProgressGuard();
        JsonObject path = args("path", "config.yml");
        for (int i = 0; i < 30; i++)
            assertFalse(guard.record("read_config", path, result("value: " + i % 2), true).stop());
    }

    @Test void economyKeepsLatestCompleteTurnWithOptionsButDoesNotRewritePersistedHistory() {
        List<JsonObject> history = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            history.add(msg("user", "old user " + i + "-".repeat(6000)));
            history.add(msg("assistant", "old assistant " + i + "-".repeat(6000)));
        }
        history.add(msg("user", "choose a solution"));
        String answer = "Option 1: fix vanilla smithing. " + "x".repeat(12000) + "Option 3: leave it unchanged.";
        history.add(msg("assistant", answer));
        var compact = DialogueTurn.economyProviderHistory(history, ZoneOffset.UTC, 20);
        assertFalse(compact.isEmpty());
        assertEquals(0, compact.size() % 2);
        assertEquals("user", compact.getFirst().get("role").getAsString());
        String latest = compact.getLast().get("content").getAsString();
        assertTrue(latest.contains("Option 1: fix vanilla smithing"));
        assertTrue(latest.contains("Option 3: leave it unchanged"));
        assertTrue(latest.contains("middle omitted"));
        assertEquals(answer, history.getLast().get("content").getAsString());
        int cost = compact.stream().mapToInt(m -> new Gson().toJson(m).length() + 1).sum();
        assertTrue(cost <= 12000);
    }

    @Test void economySkillsStayCompactAndAreAvailableOnDemand() {
        var manager = new SkillManager(temp.toFile(), () -> "env");
        for (int i = 0; i < 30; i++) {
            assertTrue(manager.save("recipe-" + i, "Description " + i + "a".repeat(210), "unique body " + i,
                    null, "", "").success());
        }
        String lean = manager.buildSkillsPromptSnippet(true);
        assertTrue(lean.length() <= 2500);
        assertFalse(lean.contains("aaaaaaaa"));
        assertTrue(lean.contains("find_skills"));
        assertTrue(manager.buildSkillsPromptSnippet(false).length() > lean.length());
        assertEquals("unique body 29", manager.loadSkill("recipe-29").content());
    }

    @Test void optionalSchemasLoadInOneTaskWithoutChangingOtherTaskOrRegistry() throws Exception {
        var registry = new ToolRegistry();
        registry.register(tool("read_config"));
        registry.register(tool("web_fetch"));
        registry.register(tool("inspect_jar_class"));
        registry.register(tool("custom_extension"));
        var first = registry.economyView();
        var second = registry.economyView();
        assertTrue(schemaNames(first).containsAll(List.of("read_config", "discover_tools", "custom_extension")));
        assertFalse(schemaNames(first).contains("web_fetch"));
        JsonArray names = new JsonArray(); names.add("web_fetch"); names.add("inspect_jar_class");
        JsonObject input = new JsonObject(); input.add("names", names);
        assertTrue(first.get("discover_tools").execute(input).get("success").getAsBoolean());
        assertTrue(schemaNames(first).containsAll(List.of("web_fetch", "inspect_jar_class")));
        assertFalse(schemaNames(second).contains("web_fetch"));
        second.restoreOptionalTools(first.exposedOptionalTools());
        assertTrue(schemaNames(second).containsAll(List.of("web_fetch", "inspect_jar_class")));
        second.restoreOptionalTools(List.of("never_registered"));
        assertFalse(second.exposedOptionalTools().contains("never_registered"));
        assertTrue(schemaNames(registry).contains("web_fetch"));
        assertFalse(schemaNames(registry).contains("discover_tools"));
    }

    @Test void diagnosticsContainOnlyNumericSizesNotContent() {
        JsonArray tools = new JsonArray(); tools.add("tool-secret");
        var data = PromptBudgetDiagnostics.measure("system-secret<available_skills>skill-secret</available_skills>",
                List.of(msg("assistant", "history-secret")), "goal-secret", "project-secret", "recall-secret", tools);
        assertFalse(data.toString().contains("secret"));
        assertTrue(data.get("skill_index_chars").getAsInt() > 0);
        assertTrue(data.get("tool_schema_json_chars").getAsInt() > 0);
        assertEquals(1, data.get("history_messages").getAsInt());
    }

    private static List<String> schemaNames(ToolRegistry registry) {
        List<String> names = new ArrayList<>();
        registry.getToolsSchemaJson().forEach(x -> names.add(x.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()));
        return names;
    }
    private static AgentTool tool(String name) {
        return new AgentTool() {
            public String getName() { return name; }
            public String getDescription() { return "test " + name; }
            public JsonObject getParametersSchema() { return new JsonObject(); }
            public JsonObject execute(JsonObject args) { return result("not needed"); }
        };
    }
    private static JsonObject result(String content) { JsonObject r = args("content", content); r.addProperty("success", true); return r; }
    private static JsonObject logs(String line) {
        JsonObject r = new JsonObject(); r.addProperty("success", true);
        JsonArray logs = new JsonArray(); logs.add(line); r.add("logs", logs); return r;
    }
    private static JsonObject msg(String role, String content) { JsonObject r = args("role", role); r.addProperty("content", content); return r; }
    private static JsonObject args(String key, String value) { JsonObject r = new JsonObject(); r.addProperty(key, value); return r; }
}
