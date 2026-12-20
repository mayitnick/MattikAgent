package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;

/**
 * Управление плагинами через RCON в Standalone CLI режиме.
 */
public class RconPluginControlTool implements AgentTool {

    private final RconClient rconClient;

    public RconPluginControlTool(RconClient rconClient) {
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "plugin_control";
    }

    @Override
    public String getDescription() {
        return "Управляет плагинами сервера через RCON: reload (перезагрузка плагина), info (версия и авторы), list (список плагинов).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject actionProp = new JsonObject();
        actionProp.addProperty("type", "string");
        actionProp.addProperty("description", "Действие: 'reload', 'info', 'list'");
        properties.add("action", actionProp);

        JsonObject nameProp = new JsonObject();
        nameProp.addProperty("type", "string");
        nameProp.addProperty("description", "Название плагина (например: 'ExecutableItems', 'Denizen')");
        properties.add("plugin_name", nameProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("action");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        if (rconClient == null) {
            result.addProperty("success", false);
            result.addProperty("error", "RCON не настроен или сервер оффлайн. Управление плагинами недоступно.");
            return result;
        }

        String action = args.has("action") ? args.get("action").getAsString().toLowerCase().trim() : "";
        String pluginName = "";
        for (String k : java.util.List.of("plugin_name", "pluginName", "plugin", "name")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                pluginName = args.get(k).getAsString().trim();
                break;
            }
        }

        try {
            switch (action) {
                case "reload" -> {
                    if (pluginName.isEmpty()) {
                        result.addProperty("success", false);
                        result.addProperty("error", "Не указано имя плагина.");
                        return result;
                    }
                    String cmd = "plugman reload " + pluginName;
                    String resp = rconClient.sendCommand(cmd);
                    if (resp.toLowerCase().contains("unknown command")) {
                        cmd = pluginName.toLowerCase() + " reload";
                        resp = rconClient.sendCommand(cmd);
                    }
                    result.addProperty("success", true);
                    result.addProperty("action", "reload");
                    result.addProperty("plugin_name", pluginName);
                    result.addProperty("output", resp);
                }
                case "list" -> {
                    String resp = rconClient.sendCommand("plugins");
                    result.addProperty("success", true);
                    result.addProperty("action", "list");
                    result.addProperty("output", resp);
                }
                case "info" -> {
                    if (pluginName.isEmpty()) {
                        result.addProperty("success", false);
                        result.addProperty("error", "Не указано имя плагина.");
                        return result;
                    }
                    String resp = rconClient.sendCommand("version " + pluginName);
                    result.addProperty("success", true);
                    result.addProperty("action", "info");
                    result.addProperty("plugin_name", pluginName);
                    result.addProperty("output", resp);
                }
                default -> {
                    result.addProperty("success", false);
                    result.addProperty("error", "Неизвестное действие: " + action + ". Доступны: reload, list, info.");
                }
            }
        } catch (Exception e) {
            result.addProperty("success", false);
            result.addProperty("error", "RCON ошибка: " + e.getMessage());
        }

        return result;
    }
}
