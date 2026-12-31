package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BoundedSearchToolsTest {
    private static final Gson GSON = new Gson();
    @TempDir Path root;

    private SecurityManager policy() {
        return new SecurityManager(root.toFile(), AgentConfig.fromMap(Map.of("security", Map.of(
                "allowed_directories", List.of("plugins"), "forbidden_files", List.of("ops.json")))));
    }

    private void write(String path, String content) throws Exception {
        Path target = root.resolve(path);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content);
    }

    private JsonObject grep(String path, String query) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("path", path);
        args.addProperty("query", query);
        args.addProperty("max_matches", 100);
        args.addProperty("context_lines", 0);
        return new GrepFilesTool(policy(), root.toFile()).execute(args);
    }

    @Test
    void giantPhysicalLineDoesNotInflateResultAndNextLineNumberIsAccurate() throws Exception {
        write("plugins/test.log", "findme " + "<\"".repeat(600000) + "\nfindme ordinary\n");
        JsonObject result = grep("plugins/test.log", "findme");
        assertTrue(result.get("success").getAsBoolean());
        assertTrue(result.get("truncated").getAsBoolean());
        assertTrue(result.get("skipped_long_lines").getAsInt() >= 1);
        assertEquals(2, result.getAsJsonArray("matches").size());
        assertEquals(2, result.getAsJsonArray("matches").get(1).getAsJsonObject().get("line").getAsInt());
        assertTrue(GSON.toJson(result).length() <= GrepFilesTool.MAX_RESULT_CHARS);
    }

    @Test
    void recursiveGrepIgnoresInternalDiagnosticsSessionsAndBackupsButExplicitFileStillWorks() throws Exception {
        write("plugins/demo/config.yml", "needle public\n");
        write("plugins/MattikAgent/agent-debug.log", "needle debug\n");
        write("plugins/MattikAgent/sessions.json", "needle session\n");
        write("plugins/MattikAgent/logs-archive/pending.log", "needle archive\n");
        write("plugins/demo/backups/old.yml", "needle backup\n");
        write("plugins/ops.json", "needle forbidden\n");
        JsonObject broad = grep("plugins", "needle");
        assertEquals(1, broad.get("total_matches").getAsInt());
        assertTrue(broad.get("skipped_internal").getAsInt() >= 4);
        assertTrue(GSON.toJson(broad).contains("public"));
        assertFalse(GSON.toJson(broad).contains("needle debug"));
        assertFalse(GSON.toJson(broad).contains("needle session"));
        assertFalse(GSON.toJson(broad).contains("needle backup"));
        assertFalse(GSON.toJson(broad).contains("needle forbidden"));
        assertEquals(1, grep("plugins/MattikAgent/agent-debug.log", "needle").get("total_matches").getAsInt());
        assertThrows(SecurityException.class, () -> grep("plugins/ops.json", "needle"));
    }

    @Test
    void recursiveFilenameSearchExcludesInternalsAndHasHardResultBudget() throws Exception {
        write("plugins/MattikAgent/agent-debug.log", "content");
        write("plugins/MattikAgent/sessions.json", "content");
        write("plugins/MattikAgent/logs-archive/old.log", "content");
        write("plugins/demo/backups/hidden.yml", "content");
        for (int i = 0; i < 160; i++) write("plugins/demo/" + "long_".repeat(12) + i + ".yml", "value");
        JsonObject args = new JsonObject();
        args.addProperty("path", "plugins");
        args.addProperty("pattern", "*");
        args.addProperty("limit", 200);
        JsonObject result = new SearchFilesTool(policy(), root.toFile()).execute(args);
        String serialized = GSON.toJson(result);
        assertTrue(result.get("success").getAsBoolean());
        assertTrue(result.get("truncated").getAsBoolean());
        assertTrue(result.getAsJsonArray("files").size() > 0);
        assertFalse(serialized.contains("agent-debug.log"));
        assertFalse(serialized.contains("sessions.json"));
        assertFalse(serialized.contains("hidden.yml"));
        assertTrue(serialized.length() <= GrepFilesTool.MAX_RESULT_CHARS);
    }

    @Test
    void manyLargeMatchPreviewsRespectTheHardSerializedResultCap() throws Exception {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 100; i++) text.append("needle ").append("<\"".repeat(500)).append("\n");
        write("plugins/large.yml", text.toString());
        JsonObject result = grep("plugins/large.yml", "needle");
        assertTrue(result.get("success").getAsBoolean());
        assertTrue(result.get("truncated").getAsBoolean());
        assertTrue(result.getAsJsonArray("matches").size() > 0);
        assertTrue(GSON.toJson(result).length() <= GrepFilesTool.MAX_RESULT_CHARS);
    }

    @Test
    void pathologicalRegexCannotConsumeUnboundedTime() throws Exception {
        write("plugins/test.yml", "a".repeat(4000) + "!\n");
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            JsonObject result = grep("plugins/test.yml", "(a+)+b");
            assertTrue(result.get("success").getAsBoolean());
            assertTrue(GSON.toJson(result).length() <= GrepFilesTool.MAX_RESULT_CHARS);
        });
    }
}