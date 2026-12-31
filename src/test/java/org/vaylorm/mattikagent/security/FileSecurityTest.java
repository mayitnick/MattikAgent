package org.vaylorm.mattikagent.security;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.tools.impl.GrepFilesTool;
import org.vaylorm.mattikagent.tools.impl.ListDirectoryTool;
import org.vaylorm.mattikagent.tools.impl.SearchFilesTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileSecurityTest {
    @TempDir Path root;

    private SecurityManager policy() {
        return new SecurityManager(root.toFile(), List.of("plugins"), List.of("ops.json"));
    }

    @Test
    void фильтрацияРекурсивногоОбхода() throws Exception {
        Path plugins = Files.createDirectories(root.resolve("plugins"));
        Files.writeString(plugins.resolve("ok.txt"), "маркер");
        Files.writeString(plugins.resolve("ops.json"), "маркер");
        Files.writeString(root.resolve("secret.txt"), "маркер");
        SecurityManager policy = policy();
        assertThrows(SecurityException.class, () -> policy.validateAndResolvePath("../secret.txt"));
        assertThrows(SecurityException.class, () -> policy.validateAndResolvePath("plugins/ops.json"));
        JsonObject args = new JsonObject();
        args.addProperty("path", "plugins");
        args.addProperty("query", "маркер");
        assertEquals(1, new GrepFilesTool(policy, root.toFile()).execute(args).get("total_matches").getAsInt());
        args.addProperty("pattern", "*");
        assertEquals(1, new SearchFilesTool(policy, root.toFile()).execute(args).get("total_found").getAsInt());
        assertEquals(1, new ListDirectoryTool(policy, root.toFile()).execute(args).get("total_files").getAsInt());
        args.addProperty("path", ".");
        assertFalse(new GrepFilesTool(policy, root.toFile()).execute(args).get("success").getAsBoolean());
        assertFalse(new SearchFilesTool(policy, root.toFile()).execute(args).get("success").getAsBoolean());
        assertFalse(new ListDirectoryTool(policy, root.toFile()).execute(args).get("success").getAsBoolean());
    }

    @Test
    void символическаяСсылкаЗапрещена() throws Exception {
        Path plugins = Files.createDirectories(root.resolve("plugins"));
        Path outside = Files.createDirectories(root.resolve("outside"));
        try {
            Files.createSymbolicLink(plugins.resolve("link"), outside);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException e) {
            assumeTrue(false, "Создание символической ссылки недоступно: " + e.getMessage());
        }
        assertThrows(SecurityException.class, () -> policy().validateAndResolvePath("plugins/link/new.txt"));
    }

    @Test
    void резервныеКопииНеПерезаписываются() throws Exception {
        Path file = Files.writeString(root.resolve("config.yml"), "первое");
        BackupManager manager = new BackupManager(root.toFile(), "backups", true, Logger.getAnonymousLogger());
        Path first = manager.createBackup(file.toFile()).toPath();
        Files.writeString(file, "второе");
        Path second = manager.createBackup(file.toFile()).toPath();
        assertNotEquals(first, second);
        assertEquals("первое", Files.readString(first));
        assertEquals("второе", Files.readString(second));
    }
    @Test
    void managedSkillStoreReadAllowedButGenericWritesDenied() throws Exception {
        Path skill = Files.createDirectories(root.resolve("plugins/MattikAgent/skills/test")).resolve("SKILL.md");
        Files.writeString(skill, "recipe");
        SecurityManager p = policy();
        assertEquals(skill.toFile(), p.validateAndResolvePath("plugins/MattikAgent/skills/test/SKILL.md"));
        assertThrows(SecurityException.class, () -> p.validateAndResolveMutationPath("plugins/MattikAgent/skills/test/SKILL.md"));
        assertThrows(SecurityException.class, () -> p.validateAndResolveMutationPath("plugins/MattikAgent/skills/.history/test/rev.md"));
        assertThrows(SecurityException.class, () -> p.validateAndResolveMutationPath("plugins/MattikAgent/skills/../skills/test/SKILL.md"));
        assertEquals(root.resolve("plugins/Other/config.yml").toFile(), p.validateAndResolveMutationPath("plugins/Other/config.yml"));
    }
}
