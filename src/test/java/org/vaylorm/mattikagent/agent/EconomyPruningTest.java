package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class EconomyPruningTest {

    @TempDir
    Path tempDir;

    private AgentEngine createEngine(boolean retainReadConfigs, int keepRecentTools) {
        AgentConfig config = AgentConfig.fromMap(Map.of(
                "agent", Map.of(
                        "mode", "economy",
                        "pruning", Map.of(
                                "keep_recent_tools", keepRecentTools,
                                "retain_read_configs", retainReadConfigs,
                                "max_tool_chars", 4000
                        )
                )
        ));
        Logger logger = Logger.getAnonymousLogger();
        return new AgentEngine(new LLMClient(config, logger), new ToolRegistry(), config, logger, tempDir.toFile(), null);
    }

    private JsonObject assistantWithToolCall(String id, String name) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "assistant");
        JsonArray calls = new JsonArray();
        JsonObject tc = new JsonObject();
        tc.addProperty("id", id);
        tc.addProperty("type", "function");
        JsonObject fn = new JsonObject();
        fn.addProperty("name", name);
        fn.addProperty("arguments", "{}");
        tc.add("function", fn);
        calls.add(tc);
        msg.add("tool_calls", calls);
        return msg;
    }

    private JsonObject toolResult(String id, String name, JsonObject content) {
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "tool");
        msg.addProperty("name", name);
        msg.addProperty("tool_call_id", id);
        msg.addProperty("content", content.toString());
        return msg;
    }

    @Test
    void сжимаетСтарыеЛогиНоСохраняетУникальныеКонфиги() {
        AgentEngine engine = createEngine(true, 2);
        JsonArray msgs = new JsonArray();

        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content", "sys");
        msgs.add(sys);

        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "task");
        msgs.add(user);

        // Ход 1: чтение файла A (уникальное, не перезаписывается)
        msgs.add(assistantWithToolCall("c1", "read_config"));
        JsonObject readA = new JsonObject();
        readA.addProperty("success", true);
        readA.addProperty("path", "plugins/a.yml");
        readA.addProperty("offset", 1);
        readA.addProperty("content", "important_key: true");
        msgs.add(toolResult("c1", "read_config", readA));

        // Ход 2: чтение логов (старое и шумное)
        msgs.add(assistantWithToolCall("c2", "get_server_logs"));
        JsonObject oldLogs = new JsonObject();
        oldLogs.addProperty("success", true);
        oldLogs.addProperty("lines_count", 100);
        oldLogs.addProperty("filtered_by", "skript");
        oldLogs.addProperty("logs", "X".repeat(5000));
        msgs.add(toolResult("c2", "get_server_logs", oldLogs));

        // Ход 3: чтение файла B, потом его правка в ходе 4
        msgs.add(assistantWithToolCall("c3", "read_config"));
        JsonObject readB = new JsonObject();
        readB.addProperty("success", true);
        readB.addProperty("path", "plugins/b.yml");
        readB.addProperty("offset", 1);
        readB.addProperty("content", "old_b: 1");
        msgs.add(toolResult("c3", "read_config", readB));

        // Ход 4 (в свежем окне): перезапись B
        msgs.add(assistantWithToolCall("c4", "write_config"));
        JsonObject writeB = new JsonObject();
        writeB.addProperty("success", true);
        writeB.addProperty("write_committed", true); // actual typed write, not just tool acknowledgement
        writeB.addProperty("path", "plugins/b.yml");
        msgs.add(toolResult("c4", "write_config", writeB));

        // Ход 5 (в свежем окне): свежие логи
        msgs.add(assistantWithToolCall("c5", "get_server_logs"));
        JsonObject freshLogs = new JsonObject();
        freshLogs.addProperty("success", true);
        freshLogs.addProperty("lines_count", 10);
        freshLogs.addProperty("logs", "FRESH_LOG_DATA");
        msgs.add(toolResult("c5", "get_server_logs", freshLogs));

        JsonArray pruned = engine.buildPrunedMessagesForEconomy(msgs);
        assertEquals(msgs.size(), pruned.size());

        // c1 (a.yml) должен остаться нетронутым
        JsonObject resC1 = JsonParser.parseString(pruned.get(3).getAsJsonObject().get("content").getAsString()).getAsJsonObject();
        assertFalse(resC1.has("pruned"));
        assertEquals("important_key: true", resC1.get("content").getAsString());

        // c2 (старые логи) должен быть сжат
        JsonObject resC2 = JsonParser.parseString(pruned.get(5).getAsJsonObject().get("content").getAsString()).getAsJsonObject();
        assertTrue(resC2.get("pruned").getAsBoolean());

        // c3 (b.yml до перезаписи) должен быть сжат
        JsonObject resC3 = JsonParser.parseString(pruned.get(7).getAsJsonObject().get("content").getAsString()).getAsJsonObject();
        assertTrue(resC3.get("pruned").getAsBoolean());

        // c5 (свежие логи в окне последних 2 ходов) должен остаться нетронутым
        JsonObject resC5 = JsonParser.parseString(pruned.get(11).getAsJsonObject().get("content").getAsString()).getAsJsonObject();
        assertFalse(resC5.has("pruned"));
        assertEquals("FRESH_LOG_DATA", resC5.get("logs").getAsString());
    }

    @Test
    void усекаетБольшойМассивЛоговВРежимеEconomy() {
        AgentEngine engine = createEngine(true, 2);
        JsonObject obj = new JsonObject();
        JsonArray logs = new JsonArray();
        for (int i = 0; i < 200; i++) {
            logs.add("Line " + i + ": " + "A".repeat(80));
        }
        obj.add("logs", logs);

        engine.sanitizeToolResult(obj);

        assertTrue(obj.get("truncated").getAsBoolean());
        JsonArray trimmed = obj.getAsJsonArray("logs");
        assertTrue(trimmed.size() < 200);
        // Для logs сохраняется хвост (самые свежие строки)
        assertTrue(trimmed.get(trimmed.size() - 1).getAsString().startsWith("Line 199:"));
    }

    @Test
    void разныеПараметрыЛоговНеСчитаютсяЗацикливанием() {
        AgentEngine engine = createEngine(true, 2);

        JsonObject day1 = new JsonObject();
        day1.addProperty("log_file", "2026-12-01-1.log.gz");
        day1.addProperty("query", "NickName");

        JsonObject day2 = new JsonObject();
        day2.addProperty("log_file", "2026-12-02-1.log.gz");
        day2.addProperty("query", "NickName");

        JsonObject day2Reordered = new JsonObject();
        day2Reordered.addProperty("query", "NickName");
        day2Reordered.addProperty("log_file", "2026-12-02-1.log.gz");

        String sig1 = engine.buildActionSignature("get_server_logs", "NickName", day1);
        String sig2 = engine.buildActionSignature("get_server_logs", "NickName", day2);
        String sig2Reordered = engine.buildActionSignature("get_server_logs", "NickName", day2Reordered);

        assertNotEquals(sig1, sig2);
        assertEquals(sig2, sig2Reordered);
    }

    @Test
    void smartCompactНеРазрываетПаруAssistantИTool() {
        AgentConfig config = AgentConfig.fromMap(Map.of("agent", Map.of("mode", "economy")));
        Logger logger = Logger.getAnonymousLogger();
        // Передаём llmClient = null, чтобы сработал локальный fallback-чекпоинт без HTTP-запросов
        AgentEngine engine = new AgentEngine(null, new ToolRegistry(), config, logger, tempDir.toFile(), null);

        JsonArray msgs = new JsonArray();
        JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content", "sys");
        msgs.add(sys);

        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "task");
        msgs.add(user);

        for (int i = 0; i < 8; i++) {
            msgs.add(assistantWithToolCall("id_" + i, "read_config"));
            JsonObject res = new JsonObject();
            res.addProperty("success", true);
            res.addProperty("path", "plugins/file_" + i + ".yml");
            res.addProperty("content", "X".repeat(2000));
            msgs.add(toolResult("id_" + i, "read_config", res));
        }

        JsonArray compacted = engine.smartCompact(msgs, null);
        assertTrue(compacted.size() >= 3);
        // Первый элемент после чекпоинта (индекс 2) НЕ должен быть role="tool"
        assertNotEquals("tool", compacted.get(2).getAsJsonObject().get("role").getAsString());
        String checkpoint = compacted.get(1).getAsJsonObject().get("content").getAsString();
        assertTrue(checkpoint.contains("<conversation-checkpoint>"));
        assertTrue(checkpoint.contains("plugins/file_0.yml"));
    }
}
