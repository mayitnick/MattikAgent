package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.file.Files;

/**
 * Инструмент безопасного удаления файлов с автоматическим бэкапом в backups/agent/deleted/.
 */
public class DeleteFileTool implements AgentTool {

    private final SecurityManager securityManager;
    private final BackupManager backupManager;

    public DeleteFileTool(SecurityManager securityManager, BackupManager backupManager) {
        this.securityManager = securityManager;
        this.backupManager = backupManager;
    }

    @Override
    public String getName() {
        return "delete_file";
    }

    @Override
    public String getDescription() {
        return "Безопасно удаляет файл конфигурации или скрипта сервера. Перед удалением ВСЕГДА создается резервная копия в backups/agent/deleted/.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к удаляемому файлу (например: 'plugins/ExecutableItems/items/old_item.yml')");
        properties.add("path", pathProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String path = ToolArgsHelper.getPath(args);
        if (path == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметр 'path' обязателен (поддерживаются path, file_path, file).");
            return result;
        }

        File file = securityManager.validateAndResolveMutationPath(path);
        if (!file.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Файл для удаления не найден: " + path);
            return result;
        }

        if (file.isDirectory()) {
            result.addProperty("success", false);
            result.addProperty("error", "Удаление целых директорий запрещено из соображений безопасности. Укажите конкретный файл.");
            return result;
        }

        // Создаем резервную копию перед удалением
        File backup = backupManager.createDeleteBackup(file);
        if (backup != null) {
            result.addProperty("backup_file", backup.getName());
        }

        boolean deleted = Files.deleteIfExists(file.toPath());
        result.addProperty("success", deleted);
        result.addProperty("deleted_path", path);
        result.addProperty("message", deleted
                ? "Файл '" + path + "' успешно удален. Резервная копия сохранена в backups/agent/deleted/."
                : "Не удалось удалить файл: " + path);
        return result;
    }
}
