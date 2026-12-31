package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LogTailSummaryTest {
    @TempDir Path temp;

    @Test void summaryGroupsRepeatedPluginFaultsWithCountsAndRedactsSecrets() throws Exception {
        Path logs = Files.createDirectories(temp.resolve("logs"));
        Files.writeString(logs.resolve("latest.log"), """
                [03:01:00] [Server thread/INFO]: Misc chatter
                [03:01:01] [Server thread/WARN]: [Skript] java.lang.NullPointerException: getAmount failed token=abc123
                [03:01:02] [Server thread/WARN]: [Skript] java.lang.NullPointerException: getAmount failed token=def456
                [03:01:03] [Server thread/ERROR]: [Denizen] Broken container
                [03:01:04] [Server thread/WARN]: [Skript] java.lang.NullPointerException: getAmount failed token=ghi
                """);
        JsonObject args = new JsonObject(); args.addProperty("summary", true);
        JsonObject result = new GetServerLogsTool(temp.toFile(), AgentConfig.fromMap(Map.of())).execute(args);
        assertTrue(result.get("success").getAsBoolean());
        assertEquals(5, result.get("sampled_lines").getAsInt());
        assertEquals(4, result.get("matched_lines").getAsInt());
        assertFalse(result.get("partial_tail").getAsBoolean());
        var group = result.getAsJsonArray("groups").get(0).getAsJsonObject();
        assertEquals("Skript", group.get("source").getAsString());
        assertEquals(3, group.get("count").getAsInt());
        assertEquals("java.lang.NullPointerException", group.get("exception").getAsString());
        assertTrue(group.get("sample").getAsString().contains("[redacted]"));
        assertFalse(result.toString().contains("abc123"));
        assertEquals("03:01:00", result.get("first_sample_time").getAsString());
        assertEquals("03:01:04", result.get("last_sample_time").getAsString());
        assertTrue(result.get("scope").getAsString().contains("not a full-history"));
    }

    @Test void boundedTailOmitsOldAndIncompleteLines() throws Exception {
        Path logs = Files.createDirectories(temp.resolve("logs"));
        Path log = logs.resolve("latest.log");
        Files.writeString(log, "[01:00:00] [Server thread/ERROR]: old-" + "x".repeat(1_100_000)
                + "\n[01:00:01] [Server thread/WARN]: recent\n[01:00:02] [Server thread/WARN]: recent\n"
                + "[01:00:03] [Server thread/ERROR]: half-written");
        JsonObject result = LogTailSummary.summarize(log.toFile(), "latest.log", 1000, "");
        assertTrue(result.get("partial_tail").getAsBoolean());
        assertTrue(result.get("sampled_tail_bytes").getAsInt() <= 1_048_576);
        assertEquals(2, result.get("matched_lines").getAsInt());
        assertFalse(result.toString().contains("old-"));
        assertFalse(result.toString().contains("half-written"));
    }
}
