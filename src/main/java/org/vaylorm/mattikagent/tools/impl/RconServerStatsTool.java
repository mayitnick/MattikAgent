package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;

/**
 * Получение статистики сервера через RCON и JVM в Standalone CLI режиме.
 */
public class RconServerStatsTool implements AgentTool {

    private final RconClient rconClient;

    public RconServerStatsTool(RconClient rconClient) {
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "get_server_stats";
    }

    @Override
    public String getDescription() {
        return "Возвращает статистику памяти JVM агента, а также данные TPS и список игроков через RCON (если сервер запущен).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("mode", "standalone");

        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory() / (1024 * 1024);
        long total = rt.totalMemory() / (1024 * 1024);
        long free = rt.freeMemory() / (1024 * 1024);

        JsonObject ram = new JsonObject();
        ram.addProperty("agent_used_mb", total - free);
        ram.addProperty("agent_total_mb", total);
        ram.addProperty("agent_max_mb", max);
        result.add("agent_memory", ram);

        if (rconClient != null && rconClient.isConnected()) {
            try {
                String tps = rconClient.sendCommand("tps");
                result.addProperty("server_tps", tps);
                String list = rconClient.sendCommand("list");
                result.addProperty("server_players", list);
            } catch (Exception e) {
                result.addProperty("rcon_warning", "RCON ошибка: " + e.getMessage());
            }
        } else {
            result.addProperty("server_status", "Сервер Minecraft оффлайн или RCON отключен");
        }

        return result;
    }
}
