package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;

/**
 * Инструмент безопасного отката файла конфигурации или скрипта к последней резервной копии .bak.
 */
public class RollbackFileTool implements AgentTool {

    private final SecurityManager securityManager;
    private final BackupManager backupManager;
    private final ServerCommandDispatcher commandDispatcher;

    public RollbackFileTool(SecurityManager securityManager, BackupManager backupManager) {
        this(securityManager, backupManager, null);
    }

    public RollbackFileTool(SecurityManager securityManager, BackupManager backupManager, ServerCommandDispatcher commandDispatcher) {
        this.securityManager = securityManager;
        this.backupManager = backupManager;
        this.commandDispatcher = commandDispatcher;
    }

    @Override
    public String getName() {
        return "rollback_file";
    }

    @Override
    public String getDescription() {
        return "Откатывает файл конфигурации или скрипт к самой свежей резервной копии (.bak). Используй при фатальных ошибках, если правка сломала плагин или по прямому требованию администратора.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к файлу для отката (например: 'plugins/ExecutableItems/items/Weapons/sword.yml')");
        properties.add("path", pathProp);

        JsonObject reloadProp = new JsonObject();
        reloadProp.addProperty("type", "string");
        reloadProp.addProperty("description", "Опционально: консольная команда сервера для перезагрузки после отката (например, 'ei reload' или 'sk reload')");
        properties.add("reload_command", reloadProp);

        JsonObject versionProp = new JsonObject();
        versionProp.addProperty("type", "string");
        versionProp.addProperty("description", "Optional version from read_config (or missing for absent target).");
        properties.add("expected_version", versionProp);
        schema.add("properties", properties);

        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        if (args == null) return SafeTextFile.error("INVALID_ARGUMENT", "Expected arguments.");
        String path = ToolArgsHelper.getPath(args);
        if (path == null || path.isBlank()) return SafeTextFile.error("INVALID_ARGUMENT", "path is required.");
        File file = securityManager.validateAndResolveMutationPath(path);
        Path canonical = SafeTextFile.canonical(file);
        synchronized (SafeTextFile.lock(canonical)) {
            try {
                // A rollback is deliberately byte-oriented: it must be able to restore a
                // valid backup even if the current file is broken or non-UTF-8.
                byte[] current = Files.exists(canonical, LinkOption.NOFOLLOW_LINKS) ? raw(canonical) : null;
                SafeTextFile.Snapshot snapshot = current == null ? null :
                        new SafeTextFile.Snapshot(canonical, current, "", false, SafeTextFile.Ending.NONE);
                SafeTextFile.checkExpected(args, snapshot);
                File restoredFrom = backupManager.findLatestBackup(file);
                if (restoredFrom == null) return SafeTextFile.error("BACKUP_NOT_FOUND", "No unambiguous backup found.");
                byte[] original = raw(restoredFrom.toPath());
                SafeTextFile.replace(canonical, snapshot, original);

                JsonObject result = new JsonObject();
                result.addProperty("success", true);
                result.addProperty("write_committed", true);
                result.addProperty("path", path);
                result.addProperty("version", SafeTextFile.digest(original));
                result.addProperty("restored_from", restoredFrom.getName());
                ReloadResult.record(args, result, commandDispatcher);
                result.addProperty("message", "Backup restored atomically. Reload outcome is reported separately.");
                return result;
            } catch (SafeTextFile.FileFailure e) {
                return SafeTextFile.error(e);
            }
        }
    }

    private static byte[] raw(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new SafeTextFile.FileFailure("NOT_REGULAR_FILE", "Expected a regular file.");
        try (var stream = Files.newInputStream(path)) {
            byte[] bytes = stream.readNBytes(16 * 1024 * 1024 + 1);
            if (bytes.length > 16 * 1024 * 1024)
                throw new SafeTextFile.FileFailure("FILE_TOO_LARGE", "Backup or target exceeds 16 MiB.");
            return bytes;
        }
    }
}
