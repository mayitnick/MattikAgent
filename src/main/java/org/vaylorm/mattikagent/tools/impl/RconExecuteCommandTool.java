package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;

/**
 * Выполнение консольных команд через RCON в Standalone CLI режиме.
 */
public class RconExecuteCommandTool implements AgentTool {

    private final RconClient rconClient;

    public RconExecuteCommandTool(RconClient rconClient) {
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "execute_command";
    }

    @Override
    public String getDescription() {
        return "Выполняет команду на сервере от имени консоли через RCON (например: 'save-all', 'whitelist add Steve', 'weather clear', 'plugins').";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject cmdProp = new JsonObject();
        cmdProp.addProperty("type", "string");
        cmdProp.addProperty("description", "Команда для выполнения (без ведущего '/')");
        properties.add("command", cmdProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("command");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        if (args == null || !args.has("command") || args.get("command").isJsonNull()) {
            result.addProperty("success", false);
            result.addProperty("error", "Не указана команда.");
            return result;
        }

        String command = args.get("command").getAsString().trim();
        if (command.startsWith("/")) {
            command = command.substring(1);
        }
        if (command.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Команда не может быть пустой.");
            return result;
        }

        if (rconClient == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Сервер Minecraft недоступен (RCON не настроен или выключен в server.properties).");
            return result;
        }

        try {
            String output = rconClient.sendCommand(command);
            result.addProperty("success", true);
            result.addProperty("command", command);
            result.addProperty("source", "rcon");
            result.addProperty("output", output.isEmpty() ? "(команда выполнена без вывода)" : output);
            return result;
        } catch (Exception e) {
            result.addProperty("success", false);
            result.addProperty("command", command);
            result.addProperty("error", "Ошибка выполнения команды через RCON: " + e.getMessage());
            return result;
        }
    }
}
