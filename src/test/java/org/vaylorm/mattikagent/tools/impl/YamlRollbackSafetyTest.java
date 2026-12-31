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
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class YamlRollbackSafetyTest {
    @TempDir Path root;
    private SecurityManager policy() {
        return new SecurityManager(root.toFile(), AgentConfig.fromMap(Map.of("security",
                Map.of("allowed_directories", List.of("plugins"), "forbidden_files", List.of("ops.json")))));
    }
    private BackupManager backup() { return new BackupManager(root.toFile(), "backups/agent", true, Logger.getAnonymousLogger()); }
    private Path file() throws Exception { return Files.createDirectories(root.resolve("plugins")).resolve("data.yml"); }
    private JsonObject args() { JsonObject a = new JsonObject(); a.addProperty("path", "plugins/data.yml"); return a; }
    private JsonObject patch() { JsonObject a = args(); a.addProperty("key", "one"); a.addProperty("value", 8); return a; }

    @Test void invalidOriginalYamlAndInvalidUtf8AreNotRewritten() throws Exception {
        Path p = file();
        BackupManager manager = backup();
        var tool = new PatchYamlConfigTool(policy(), manager);
        Files.writeString(p, "one: [invalid\n");
        assertFalse(tool.execute(patch()).get("success").getAsBoolean());
        assertEquals("one: [invalid\n", Files.readString(p));
        assertNull(manager.findLatestBackup(p.toFile()));
        byte[] malformed = {(byte) 0xf0, (byte) 0xff};
        Files.write(p, malformed);
        assertEquals("INVALID_ENCODING", tool.execute(patch()).get("error_code").getAsString());
        assertArrayEquals(malformed, Files.readAllBytes(p));
    }

    @Test void preservesBomCrLfAndCommentForValidatedScalarPatch() throws Exception {
        Path p = file();
        Files.writeString(p, "\uFEFF# comment\r\none: 1 # inline\r\ntwo: 2\r\n");
        var tool = new PatchYamlConfigTool(policy(), backup());
        JsonObject a = patch();
        a.addProperty("expected_version", new ReadConfigTool(policy()).execute(args()).get("version").getAsString());
        JsonObject result = tool.execute(a);
        assertTrue(result.get("success").getAsBoolean(), result.toString());
        assertEquals("\uFEFF# comment\r\none: 8 # inline\r\ntwo: 2\r\n", Files.readString(p));
        assertEquals("VERSION_CONFLICT", tool.execute(a).get("error_code").getAsString());
    }

    @Test void rollbackRestoresRawBytesAndReportsUnknownReloadSeparately() throws Exception {
        Path p = file();
        byte[] original = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'a', 13, 10, (byte) 0xff};
        Files.write(p, original);
        BackupManager manager = backup();
        manager.createBackup(p.toFile());
        Files.writeString(p, "broken");
        JsonObject a = args();
        a.addProperty("reload_command", "reload");
        JsonObject result = new RollbackFileTool(policy(), manager, command -> { throw new IOExceptionForTest(); }).execute(a);
        assertTrue(result.get("write_committed").getAsBoolean());
        assertTrue(result.get("outcome_unknown").getAsBoolean());
        assertArrayEquals(original, Files.readAllBytes(p));
    }

    @Test void modernBackupWithSameBasenameDoesNotRestoreAnotherPlugin() throws Exception {
        Path p = file();
        BackupManager manager = backup();
        Path other = Files.createDirectories(root.resolve("plugins/other")).resolve("data.yml");
        Files.writeString(other, "unrelated");
        manager.createBackup(other.toFile());
        Files.writeString(p, "original");
        assertFalse(new RollbackFileTool(policy(), manager).execute(args()).get("success").getAsBoolean());
        assertEquals("original", Files.readString(p));
    }

    private static class IOExceptionForTest extends Exception {}
}
