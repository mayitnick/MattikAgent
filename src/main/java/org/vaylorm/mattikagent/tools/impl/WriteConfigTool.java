package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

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

        File file = securityManager.validateAndResolvePath(path);

        File backup = null;
        if (file.exists()) {
            backup = backupManager.createBackup(file);
        } else {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
        }

        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);

        result.addProperty("success", true);
        result.addProperty("path", path);
        result.addProperty("bytes_written", content.getBytes(StandardCharsets.UTF_8).length);
        if (backup != null) {
            result.addProperty("backup_file", backup.getName());
        }

        // Турбо-действие: мгновенная перезагрузка при наличии reload_command
        if (args.has("reload_command") && !args.get("reload_command").isJsonNull()) {
            String reloadCmd = args.get("reload_command").getAsString().trim();
            if (reloadCmd.startsWith("/")) reloadCmd = reloadCmd.substring(1);

            if (!reloadCmd.isEmpty() && commandDispatcher != null) {
                try {
                    String reloadOutput = commandDispatcher.dispatch(reloadCmd);
                    result.addProperty("reload_executed", true);
                    result.addProperty("reload_command", reloadCmd);
                    result.addProperty("reload_output", reloadOutput.isEmpty() ? "(команда выполнена без вывода)" : reloadOutput);
                } catch (Exception e) {
                    result.addProperty("reload_executed", false);
                    result.addProperty("reload_error", "Ошибка при выполнении reload_command: " + e.getMessage());
                }
            }
        }

        result.addProperty("message", "Файл '" + path + "' успешно записан." +
                (backup != null ? " Создан бэкап: " + backup.getName() : " (создан новый файл)") +
                (result.has("reload_output") ? " [Reload: " + result.get("reload_output").getAsString() + "]" : ""));

        return result;
    }
}
