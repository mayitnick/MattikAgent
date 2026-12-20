package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;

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

        File file = securityManager.validateAndResolvePath(path);

        File restoredFrom = backupManager.restoreLatestBackup(file);
        if (restoredFrom == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Резервная копия .bak для файла '" + path + "' не найдена.");
            return result;
        }

        result.addProperty("success", true);
        result.addProperty("path", path);
        result.addProperty("restored_from", restoredFrom.getName());

        if (args.has("reload_command") && !args.get("reload_command").isJsonNull() && commandDispatcher != null) {
            String reloadCmd = args.get("reload_command").getAsString().trim();
            if (reloadCmd.startsWith("/")) reloadCmd = reloadCmd.substring(1);
            if (!reloadCmd.isEmpty()) {
                try {
                    String reloadOutput = commandDispatcher.dispatch(reloadCmd);
                    result.addProperty("reload_output", reloadOutput.isEmpty() ? "(выполнено)" : reloadOutput);
                } catch (Exception e) {
                    result.addProperty("reload_error", e.getMessage());
                }
            }
        }

        result.addProperty("message", "Файл '" + path + "' успешно откачен из бэкапа: " + restoredFrom.getName() +
                (result.has("reload_output") ? " [Reload: " + result.get("reload_output").getAsString() + "]" : ""));

        return result;
    }
}
