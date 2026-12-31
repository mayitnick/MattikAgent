package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DeveloperFeedbackToolTest {
    @TempDir Path temp;
    private static final String TOOL = "leave_developer_feedback";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-20T18:10:00Z"), ZoneOffset.UTC);

    @Test
    void configAndRegistryRequireExplicitOptIn() {
        var registry = new ToolRegistry();
        assertFalse(AgentConfig.fromMap(Map.of()).isDeveloperFeedbackEnabled());
        var disabled = AgentConfig.fromMap(Map.of("agent", Map.of("developer_feedback", Map.of("enabled", false))));
        DeveloperFeedbackTool.registerIfEnabled(registry, temp, disabled::isDeveloperFeedbackEnabled);
        assertNull(registry.get(TOOL));
        assertTrue(registry.getToolsSchemaJson().isEmpty());

        var enabled = AgentConfig.fromMap(Map.of("agent", Map.of("developer_feedback", Map.of("enabled", true))));
        DeveloperFeedbackTool.registerIfEnabled(registry, temp, enabled::isDeveloperFeedbackEnabled);
        assertNotNull(registry.get(TOOL));
        assertTrue(registry.getToolsSchemaJson().toString().contains(TOOL));
        assertFalse(Files.exists(temp.resolve("developer-feedback.log")));
    }

    @Test
    void appendsNotesWithoutOverwritingAndIgnoresConsecutiveDuplicates() throws Exception {
        Path file = temp.resolve("developer-feedback.log");
        Files.writeString(file, "Прежняя запись\n");
        var tool = new DeveloperFeedbackTool(temp, () -> true, CLOCK);
        assertTrue(ok(tool.execute(note("missing_tool", "Сравнение YAML сэкономило бы два шага."))));
        assertTrue(ok(tool.execute(note("missing_tool", "сравнение  YAML сэкономило бы два шага."))));
        assertTrue(ok(tool.execute(note("works_well", "Полезна проверка\nпосле перезапуска."))));
        assertEquals(List.of("Прежняя запись",
                "[2026-12-20T18:10:00Z] [missing_tool] Сравнение YAML сэкономило бы два шага.",
                "[2026-12-20T18:10:00Z] [works_well] Полезна проверка после перезапуска."),
                Files.readAllLines(file));
    }

    @Test
    void disablingAfterRegistrationBlocksWrites() throws Exception {
        var enabled = new AtomicBoolean(true);
        var registry = new ToolRegistry();
        DeveloperFeedbackTool.registerIfEnabled(registry, temp, enabled::get);
        enabled.set(false);
        assertFalse(ok(registry.get(TOOL).execute(note("other", "Заметка"))));
        assertFalse(Files.exists(temp.resolve("developer-feedback.log")));
    }

    @Test
    void refusesUnexpectedArgumentsOversizedNotesAndCommonSecretFormats() {
        var tool = new DeveloperFeedbackTool(temp, () -> true, CLOCK);
        var path = note("other", "Заметка");
        path.addProperty("file", "other.log");
        assertFalse(ok(tool.execute(path)));
        assertFalse(ok(tool.execute(note("other", "a".repeat(801)))));
        assertFalse(ok(tool.execute(note("unknown", "Заметка"))));
        assertFalse(ok(tool.execute(note("other", "Последняя проверка: token=redacted-synthetic-test"))));
        assertFalse(ok(tool.execute(note("other", "\t\u0000"))));
        assertFalse(Files.exists(temp.resolve("developer-feedback.log")));
    }

    @Test
    void fullJournalIsNeverTruncatedOrOverwritten() throws Exception {
        Path file = temp.resolve("developer-feedback.log");
        byte[] full = new byte[256 * 1024];
        Files.write(file, full);
        var tool = new DeveloperFeedbackTool(temp, () -> true, CLOCK);
        assertFalse(ok(tool.execute(note("improvement", "Проверка лимита."))));
        assertArrayEquals(full, Files.readAllBytes(file));
    }

    @Test
    void refusesNonRegularLogTarget() throws Exception {
        Path file = temp.resolve("developer-feedback.log");
        Files.createDirectory(file);
        var tool = new DeveloperFeedbackTool(temp, () -> true, CLOCK);
        assertFalse(ok(tool.execute(note("other", "Проверка."))));
        assertTrue(Files.isDirectory(file));
    }

    @Test
    void agentFinishesNormalReplyAfterLeavingFeedbackViaItsTool() throws Exception {
        var config = AgentConfig.fromMap(Map.of("agent", Map.of("developer_feedback", Map.of("enabled", true))));
        var logger = java.util.logging.Logger.getAnonymousLogger();
        var tools = new ToolRegistry();
        DeveloperFeedbackTool.registerIfEnabled(tools, temp, config::isDeveloperFeedbackEnabled);
        var model = new LLMClient(config, logger) {
            private int iteration;
            @Override public LLMResponse chat(JsonArray messages, JsonArray schemas, String choice, AtomicBoolean signal) {
                assertTrue(schemas.toString().contains(TOOL));
                var raw = new JsonObject();
                raw.addProperty("role", "assistant");
                if (iteration++ == 0) {
                    var fn = new JsonObject();
                    fn.addProperty("name", TOOL);
                    String params = note("missing_tool", "Сравнение YAML сократило бы ручную работу.").toString();
                    fn.addProperty("arguments", params);
                    var call = new JsonObject();
                    call.addProperty("id", "feedback1");
                    call.addProperty("type", "function");
                    call.add("function", fn);
                    var calls = new JsonArray();
                    calls.add(call);
                    raw.add("tool_calls", calls);
                    return new LLMResponse("", List.of(new LLMResponse.ToolCall("feedback1", TOOL, params)), raw, 0, 0, 0, 0, false, "tool_calls");
                }
                var last = messages.get(messages.size() - 1).getAsJsonObject();
                assertEquals("tool", last.get("role").getAsString());
                assertTrue(last.get("content").getAsString().contains("локальный журнал"));
                raw.addProperty("content", "Конфиги проверены.");
                return new LLMResponse("Конфиги проверены.", List.of(), raw);
            }
        };
        var engine = new AgentEngine(model, tools, config, logger, temp.toFile(), null);
        assertEquals("Конфиги проверены.", engine.processQuery("test", "Сверь конфиги", "admin")
                .get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(1, Files.readAllLines(temp.resolve("developer-feedback.log")).size());
        assertTrue(Files.readString(temp.resolve("developer-feedback.log")).contains("Сравнение YAML"));
    }

    private static JsonObject note(String kind, String text) {
        var args = new JsonObject();
        args.addProperty("kind", kind);
        args.addProperty("note", text);
        return args;
    }

    private static boolean ok(JsonObject response) {
        return response.get("success").getAsBoolean();
    }
}
