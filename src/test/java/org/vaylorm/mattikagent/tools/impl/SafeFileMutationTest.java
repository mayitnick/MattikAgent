package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class SafeFileMutationTest {
    @TempDir Path root;
    private SecurityManager policy() {
        return new SecurityManager(root.toFile(), AgentConfig.fromMap(Map.of("security",
                Map.of("allowed_directories", List.of("plugins"), "forbidden_files", List.of("ops.json")))));
    }
    private BackupManager backup() { return new BackupManager(root.toFile(), "backups/agent", true, Logger.getAnonymousLogger()); }
    private Path file() throws Exception { return Files.createDirectories(root.resolve("plugins")).resolve("data.yml"); }
    private JsonObject args() { JsonObject a = new JsonObject(); a.addProperty("path", "plugins/data.yml"); return a; }
    private JsonObject edit(String oldText, String newText) { JsonObject a = args(); a.addProperty("old_text", oldText); a.addProperty("new_text", newText); return a; }
    private JsonObject write(String text) { JsonObject a = args(); a.addProperty("content", text); return a; }
    private void error(JsonObject result, String code) { assertFalse(result.get("success").getAsBoolean()); assertEquals(code, result.get("error_code").getAsString()); }

    @Test void invalidEncodingIsRejectedByAllThreeToolsWithoutChangingBytes() throws Exception {
        Path file = file(); byte[] bytes = {(byte) 0xf0, (byte) 0x80, (byte) 0x80, (byte) 0xff}; Files.write(file, bytes);
        error(new ReadConfigTool(policy()).execute(args()), "INVALID_ENCODING");
        error(new EditFileTool(policy(), backup()).execute(edit("x", "y")), "INVALID_ENCODING");
        error(new WriteConfigTool(policy(), backup()).execute(write("new value")), "INVALID_ENCODING");
        assertArrayEquals(bytes, Files.readAllBytes(file));
    }
    @Test void versionAndBomCrLfSurviveMutation() throws Exception {
        Path p = file(); Files.writeString(p, "\uFEFFalpha: 1\r\nbeta: 2\r\n");
        JsonObject first = new ReadConfigTool(policy()).execute(args());
        assertTrue(first.get("success").getAsBoolean());
        assertEquals("UTF-8 BOM", first.get("encoding").getAsString());
        assertEquals("CRLF", first.get("line_endings").getAsString());
        assertTrue(first.get("content").getAsString().startsWith("1: alpha"));
        JsonObject edit = edit("beta: 2", "beta: 3\nextra: 4"); edit.addProperty("expected_version", first.get("version").getAsString());
        JsonObject changed = new EditFileTool(policy(), backup()).execute(edit);
        assertTrue(changed.get("success").getAsBoolean());
        assertEquals("\uFEFFalpha: 1\r\nbeta: 3\r\nextra: 4\r\n", Files.readString(p));
        JsonObject stale = write("unsafe"); stale.addProperty("expected_version", first.get("version").getAsString());
        error(new WriteConfigTool(policy(), backup()).execute(stale), "VERSION_CONFLICT");
        assertEquals("\uFEFFalpha: 1\r\nbeta: 3\r\nextra: 4\r\n", Files.readString(p));
        JsonObject rewrite = write("new: 1\nnext: 2\n"); rewrite.addProperty("expected_version", changed.get("version").getAsString());
        assertTrue(new WriteConfigTool(policy(), backup()).execute(rewrite).get("success").getAsBoolean());
        assertEquals("\uFEFFnew: 1\r\nnext: 2\r\n", Files.readString(p));
        try (var files = Files.list(p.getParent())) { assertEquals(1, files.count()); }
    }
    @Test void sameExpectedVersionConcurrentWritersHaveExactlyOneWinner() throws Exception {
        Path p = file(); Files.writeString(p, "a: 1\n");
        String version = new ReadConfigTool(policy()).execute(args()).get("version").getAsString();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { start.await(); JsonObject a = write("a: 2\n"); a.addProperty("expected_version", version); return new WriteConfigTool(policy(), backup()).execute(a); });
            var second = executor.submit(() -> { start.await(); JsonObject a = edit("a: 1", "a: 3"); a.addProperty("expected_version", version); return new EditFileTool(policy(), backup()).execute(a); });
            start.countDown(); JsonObject r1 = first.get(5, TimeUnit.SECONDS), r2 = second.get(5, TimeUnit.SECONDS);
            assertNotEquals(r1.get("success").getAsBoolean(), r2.get("success").getAsBoolean());
            error(r1.get("success").getAsBoolean() ? r2 : r1, "VERSION_CONFLICT");
            assertTrue(List.of("a: 2\n", "a: 3\n").contains(Files.readString(p)));
        }
    }
    @Test void mixedLineEndingsAndRedactionMarkersAreNotOverwritten() throws Exception {
        Path p = file(); Files.writeString(p, "a\r\nb\n");
        error(new WriteConfigTool(policy(), backup()).execute(write("x")), "MIXED_LINE_ENDINGS");
        assertEquals("a\r\nb\n", Files.readString(p));
        Files.writeString(p, "password: original\n");
        error(new WriteConfigTool(policy(), backup()).execute(write("password: [REDACTED]\n")), "REDACTED_CONTENT");
        assertEquals("password: original\n", Files.readString(p));
    }
    @Test void unknownReloadDoesNotEraseCommittedWriteStatus() throws Exception {
        Path p = file(); Files.writeString(p, "before");
        WriteConfigTool writer = new WriteConfigTool(policy(), backup(), command -> {
            throw new ExecuteCommandTool.DispatchFailure(ExecuteCommandTool.DispatchStatus.UNKNOWN, "timeout", null);
        });
        JsonObject a = write("committed"); a.addProperty("reload_command", "reload synthetic");
        JsonObject r = writer.execute(a);
        assertTrue(r.get("success").getAsBoolean()); assertTrue(r.get("write_committed").getAsBoolean());
        assertFalse(r.get("reload_verified").getAsBoolean()); assertTrue(r.get("outcome_unknown").getAsBoolean());
        assertEquals("UNKNOWN", r.get("reload_status").getAsString()); assertEquals("committed", Files.readString(p));
    }
    @Test void creatingConfigUsesAtomicWriteAndDetectsExistingTarget() throws Exception {
        Path p = file(); JsonObject a = write("new: true\n"); a.addProperty("expected_version", "missing");
        assertTrue(new WriteConfigTool(policy(), backup()).execute(a).get("success").getAsBoolean());
        error(new WriteConfigTool(policy(), backup()).execute(a), "VERSION_CONFLICT");
        assertEquals("new: true\n", Files.readString(p));
    }
}
