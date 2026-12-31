package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;

public class WriteConfigTool implements AgentTool {

    private final SecurityManager securityManager;
    private final BackupManager backupManager;
    private final ServerCommandDispatcher commandDispatcher;

    public WriteConfigTool(SecurityManager securityManager, BackupManager backupManager) {
        this(securityManager, backupManager, null);
    }

    public WriteConfigTool(SecurityManager securityManager, BackupManager backupManager, ServerCommandDispatcher commandDispatcher) {
        this.securityManager = securityManager;
        this.backupManager = backupManager;
        this.commandDispatcher = commandDispatcher;
    }

    @Override
    public String getName() {
        return "write_config";
    }

    @Override
    public String getDescription() {
        return "Полностью перезаписывает файл конфигурации новым содержимым с автоматическим созданием бэкапа. Поддерживает параметр 'reload_command' для мгновенной перезагрузки плагина за один шаг!";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к файлу для записи");
        properties.add("path", pathProp);
        JsonObject versionProp = new JsonObject();
        versionProp.addProperty("type", "string");
        versionProp.addProperty("description", "Optional version from read_config (or missing for creation). Rejects stale snapshots.");
        properties.add("expected_version", versionProp);

        JsonObject contentProp = new JsonObject();
        contentProp.addProperty("type", "string");
        contentProp.addProperty("description", "Полный текст нового содержимого файла");
        properties.add("content", contentProp);

        JsonObject reloadProp = new JsonObject();
        reloadProp.addProperty("type", "string");
        reloadProp.addProperty("description", "Опционально: консольная команда сервера для мгновенной перезагрузки (например, 'ei reload' или 'sk reload autodrop'). Если указана, инструмент запишет файл, выполнит команду и вернет результат компиляции в одном шаге!");
        properties.add("reload_command", reloadProp);

        schema.add("properties", properties);

        com.google.gson.JsonArray required = new com.google.gson.JsonArray();
        required.add("path");
        required.add("content");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();

        if (args == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Аргументы вызова отсутствуют.");
            return result;
        }

        String path = ToolArgsHelper.getPath(args);
        String content = ToolArgsHelper.getContent(args);

        if (path == null || path.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Не указан путь к файлу (параметр 'path'). Доступные ключи: " + args.keySet());
            return result;
        }

        if (content == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Не передано содержимое файла (параметр 'content'). Доступные ключи: " + args.keySet());
            return result;
        }

        File file = securityManager.validateAndResolveMutationPath(path);
        Path canonical = SafeTextFile.canonical(file);
        synchronized (SafeTextFile.lock(canonical)) {
            try {
                SafeTextFile.Snapshot existing = Files.exists(canonical, LinkOption.NOFOLLOW_LINKS)
                        ? SafeTextFile.read(canonical) : null;
                SafeTextFile.checkExpected(args, existing);
                byte[] bytes = SafeTextFile.encode(existing, content);
                JsonObject syntaxError = ValidateArtifactTool.prospectiveSyntaxError(canonical, bytes);
                if (syntaxError != null) return syntaxError;
                SafeTextFile.assertUnchanged(canonical, existing);
                File backup = existing != null ? backupManager.createBackup(file) : null;
                SafeTextFile.replace(canonical, existing, bytes);
                result.addProperty("success", true);
                result.addProperty("write_committed", true);
                result.addProperty("created", existing == null);
                result.addProperty("path", path);
                result.addProperty("version", SafeTextFile.digest(bytes));
                result.addProperty("bytes_written", bytes.length);
                if (backup != null) result.addProperty("backup_file", backup.getName());
                ReloadResult.record(args, result, commandDispatcher);
                result.addProperty("message", "File committed atomically. Reload result (if requested) is reported separately.");
            } catch (SafeTextFile.FileFailure e) {
                return SafeTextFile.error(e);
            }
        }

        return result;
    }
}
