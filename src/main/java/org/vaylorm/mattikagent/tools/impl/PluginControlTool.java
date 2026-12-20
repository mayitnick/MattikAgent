package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.PaperMainThreadExecutor;

import java.util.ArrayList;
import java.util.List;

/**
 * Инструмент для управления и перезагрузки плагинов сервера (reload, info, list).
 * Поддерживает как нативное управление через Bukkit, так и команды через RCON в Standalone-режиме.
 */
public class PluginControlTool implements AgentTool {

    private final MattikAgentPlugin mainPlugin;
    private final RconClient rconClient;

    public PluginControlTool(MattikAgentPlugin mainPlugin) {
        this(mainPlugin, null);
    }

    public PluginControlTool(RconClient rconClient) {
        this(null, rconClient);
    }

    public PluginControlTool(MattikAgentPlugin mainPlugin, RconClient rconClient) {
        this.mainPlugin = mainPlugin;
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "plugin_control";
    }

    @Override
    public String getDescription() {
        return "Управляет плагинами сервера: reload (перезагрузка конфигурации плагина), info (версия и авторы), list (список всех установленных плагинов).";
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
        nameProp.addProperty("description", "Название плагина (например: 'ExecutableItems', 'Denizen', 'DiscordSRV', 'LuckPerms', 'MattikAgent')");
        properties.add("plugin_name", nameProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("action");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        boolean bukkitAvailable = false;
        try {
            bukkitAvailable = Bukkit.getServer() != null && mainPlugin != null && mainPlugin.isEnabled();
        } catch (Throwable ignored) {}

        if (bukkitAvailable) {
            return PaperMainThreadExecutor.call(mainPlugin, () -> executeOnMainThread(args));
        }

        // Если Standalone режим с RCON
        if (rconClient != null) {
            return executeViaRcon(args);
        }

        JsonObject offline = new JsonObject();
        offline.addProperty("success", false);
        offline.addProperty("error", "Сервер Minecraft оффлайн (Standalone CLI режим без RCON). Управление плагинами недоступно.");
        return offline;
    }

    private JsonObject executeViaRcon(JsonObject args) {
        JsonObject result = new JsonObject();
        String action = args.has("action") ? args.get("action").getAsString().toLowerCase().trim() : "";
        String pluginName = extractPluginName(args);

        try {
            switch (action) {
                case "reload" -> {
                    if (pluginName.isEmpty()) {
                        result.addProperty("success", false);
                        result.addProperty("error", "Не указано имя плагина для перезагрузки.");
                        return result;
                    }
                    // Пробуем стандартные команды перезагрузки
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
                    result.addProperty("message", "Результат перезагрузки через RCON:\n" + resp);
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
                    result.addProperty("error", "Неизвестное действие: " + action);
                }
            }
        } catch (Exception e) {
            result.addProperty("success", false);
            result.addProperty("error", "RCON ошибка: " + e.getMessage());
        }

        return result;
    }

    private JsonObject executeOnMainThread(JsonObject args) {
        JsonObject result = new JsonObject();
        String action = args.has("action") ? args.get("action").getAsString().toLowerCase().trim() : "list";
        String pluginName = extractPluginName(args);

        PluginManager pm = Bukkit.getPluginManager();

        switch (action) {
            case "reload" -> {
                if (pluginName.isEmpty()) {
                    result.addProperty("success", false);
                    result.addProperty("error", "Не указано имя плагина для перезагрузки.");
                    return result;
                }
                if (pluginName.equalsIgnoreCase("MattikAgent")) {
                    mainPlugin.reloadAgentConfig();
                    result.addProperty("success", true);
                    result.addProperty("message", "Конфигурация MattikAgent успешно перезагружена на лету.");
                    return result;
                }
                Plugin target = pm.getPlugin(pluginName);
                if (target == null) {
                    result.addProperty("success", false);
                    result.addProperty("error", "Плагин '" + pluginName + "' не найден среди установленных на сервере.");
                    return result;
                }
                try {
                    target.reloadConfig();
                    result.addProperty("success", true);
                    result.addProperty("message", "Конфигурация плагина " + target.getName() + " успешно перезагружена методом reloadConfig().");
                } catch (Exception e) {
                    result.addProperty("success", false);
                    result.addProperty("error", "Ошибка при reloadConfig: " + e.getMessage());
                }
            }
            case "list" -> {
                Plugin[] plugins = pm.getPlugins();
                JsonArray arr = new JsonArray();
                int enabledCount = 0;
                for (Plugin p : plugins) {
                    JsonObject item = new JsonObject();
                    item.addProperty("name", p.getName());
                    item.addProperty("version", p.getPluginMeta().getVersion());
                    item.addProperty("enabled", p.isEnabled());
                    if (p.isEnabled()) enabledCount++;
                    arr.add(item);
                }
                result.addProperty("success", true);
                result.addProperty("total", plugins.length);
                result.addProperty("enabled_count", enabledCount);
                result.add("plugins", arr);
            }
            case "info" -> {
                if (pluginName.isEmpty()) {
                    result.addProperty("success", false);
                    result.addProperty("error", "Не указано имя плагина.");
                    return result;
                }
                Plugin target = pm.getPlugin(pluginName);
                if (target == null) {
                    result.addProperty("success", false);
                    result.addProperty("error", "Плагин '" + pluginName + "' не найден.");
                    return result;
                }
                result.addProperty("success", true);
                result.addProperty("name", target.getName());
                result.addProperty("version", target.getPluginMeta().getVersion());
                result.addProperty("enabled", target.isEnabled());
                result.addProperty("description", target.getPluginMeta().getDescription());
                result.addProperty("authors", String.join(", ", target.getPluginMeta().getAuthors()));
            }
            default -> {
                result.addProperty("success", false);
                result.addProperty("error", "Неизвестное действие: " + action + ". Доступны: reload, list, info.");
            }
        }

        return result;
    }

    private String extractPluginName(JsonObject args) {
        if (args == null) return "";
        for (String k : java.util.List.of("plugin_name", "pluginName", "plugin", "name")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                return args.get(k).getAsString().trim();
            }
        }
        return "";
    }
}
