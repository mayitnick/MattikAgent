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

class FileToolsTest {

    @TempDir
    Path root;

    private SecurityManager policy() {
        AgentConfig config = AgentConfig.fromMap(Map.of(
                "security", Map.of(
                        "allowed_directories", List.of("plugins"),
                        "forbidden_files", List.of("ops.json")
                )
        ));
        return new SecurityManager(root.toFile(), config);
    }

    private BackupManager backup() {
        return new BackupManager(root.toFile(), "backups/agent/", true, Logger.getAnonymousLogger());
    }

    @Test
    void readConfigЧитаетПоСтранично() throws Exception {
        Path file = Files.createDirectories(root.resolve("plugins")).resolve("big.yml");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 10; i++) sb.append("line").append(i).append(": value").append(i).append("\n");
        Files.writeString(file, sb.toString());

        ReadConfigTool tool = new ReadConfigTool(policy());
        JsonObject args = new JsonObject();
        args.addProperty("path", "plugins/big.yml");
        args.addProperty("offset", 3);
        args.addProperty("limit", 2);
        JsonObject res = tool.execute(args);

        assertTrue(res.get("success").getAsBoolean());
        assertEquals(10, res.get("total_lines").getAsInt());
        assertEquals(2, res.get("lines_read").getAsInt());
        String content = res.get("content").getAsString();
        assertTrue(content.contains("3: line3: value3"));
        assertTrue(content.contains("4: line4: value4"));
        assertFalse(content.contains("line5"));
        assertTrue(res.get("has_more").getAsBoolean());
        assertEquals(5, res.get("next_offset").getAsInt());
    }

    @Test
    void readConfigМаскируетСекреты() throws Exception {
        Path file = Files.createDirectories(root.resolve("plugins")).resolve("secret.yml");
        Files.writeString(file, "password: hunter2\napi_key: sk-verysecretvalue12345\n");

        ReadConfigTool tool = new ReadConfigTool(policy());
        JsonObject args = new JsonObject();
        args.addProperty("path", "plugins/secret.yml");
        JsonObject res = tool.execute(args);

        String content = res.get("content").getAsString();
        assertTrue(content.contains("[REDACTED]"));
        assertFalse(content.contains("sk-verysecretvalue12345"));
    }

    @Test
    void patchYamlСохраняетКомментарииИФорматирование() throws Exception {
        Path file = Files.createDirectories(root.resolve("plugins")).resolve("config.yml");
        String original = """
                # Главный комментарий
                settings:
                  spawn:
                    radius: 5 # прежний радиус
                    enabled: true
                other: 1
                """;
        Files.writeString(file, original);

        com.google.gson.JsonPrimitive value = new com.google.gson.JsonPrimitive("25");
        boolean patched = YamlTextPatcher.patchScalar(file.toFile(), "settings.spawn.radius", value);
        assertTrue(patched);

        String updated = Files.readString(file);
        assertTrue(updated.contains("# Главный комментарий"), "Комментарий должен сохраниться");
        assertTrue(updated.contains("radius: 25 # прежний радиус"), "Значение и комментарий остаются в строке");
        assertTrue(updated.contains("enabled: true"));
        assertTrue(updated.contains("other: 1"));
    }

    @Test
    void editFileТочечноЗаменяетИДелаетБэкап() throws Exception {
        Path file = Files.createDirectories(root.resolve("plugins")).resolve("cfg.yml");
        Files.writeString(file, "a: 1\nb: 2\nc: 3\n");

        EditFileTool tool = new EditFileTool(policy(), backup(), null);
        JsonObject args = new JsonObject();
        args.addProperty("path", "plugins/cfg.yml");
        args.addProperty("old_text", "b: 2");
        args.addProperty("new_text", "b: 222");
        JsonObject res = tool.execute(args);

        assertTrue(res.get("success").getAsBoolean());
        String updated = Files.readString(file);
        assertTrue(updated.contains("b: 222"));
        assertTrue(updated.contains("a: 1"));
        assertTrue(updated.contains("c: 3"));
        assertNotNull(res.get("backup_file"));
    }

    @Test
    void rollbackВосстанавливаетПоследнийБэкап() throws Exception {
        Path file = Files.createDirectories(root.resolve("plugins")).resolve("cfg.yml");
        Files.writeString(file, "old: value\n");

        BackupManager bm = backup();
        bm.createBackup(file.toFile());
        Files.writeString(file, "new: broken\n");

        RollbackFileTool tool = new RollbackFileTool(policy(), bm, null);
        JsonObject args = new JsonObject();
        args.addProperty("path", "plugins/cfg.yml");
        JsonObject res = tool.execute(args);

        assertTrue(res.get("success").getAsBoolean());
        assertEquals("old: value\n", Files.readString(file));
    }

    @Test
    void writeConfigНеДаётВыйтиЗаSandbox() {
        WriteConfigTool tool = new WriteConfigTool(policy(), backup(), null);
        JsonObject args = new JsonObject();
        args.addProperty("path", "../evil.yml");
        args.addProperty("content", "boom");
        assertThrows(SecurityException.class, () -> tool.execute(args));
    }
}
