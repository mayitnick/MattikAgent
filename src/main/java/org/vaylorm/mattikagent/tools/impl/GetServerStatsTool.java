package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.PaperMainThreadExecutor;

public class GetServerStatsTool implements AgentTool {

    private final Plugin plugin;
    private final RconClient rconClient;

    public GetServerStatsTool(Plugin plugin) {
        this(plugin, null);
    }

    public GetServerStatsTool(RconClient rconClient) {
        this(null, rconClient);
    }

    public GetServerStatsTool(Plugin plugin, RconClient rconClient) {
        this.plugin = plugin;
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "get_server_stats";
    }

    @Override
    public String getDescription() {
        return "Возвращает текущую статистику сервера: TPS, среднее время тика (MSPT), использование оперативной памяти JVM, список онлайн игроков и информацию о мирах.";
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
        boolean bukkitAvailable = false;
        try {
            bukkitAvailable = Bukkit.getServer() != null && plugin != null && plugin.isEnabled();
        } catch (Throwable ignored) {}

        if (bukkitAvailable) {
            return PaperMainThreadExecutor.call(plugin, this::collectStats);
        }

        // Standalone CLI режим
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("mode", "standalone");

        // Память локальной JVM
        Runtime runtime = Runtime.getRuntime();
        long maxMem = runtime.maxMemory() / (1024 * 1024);
        long totalMem = runtime.totalMemory() / (1024 * 1024);
        long freeMem = runtime.freeMemory() / (1024 * 1024);
        long usedMem = totalMem - freeMem;

        JsonObject ram = new JsonObject();
        ram.addProperty("agent_jvm_used_mb", usedMem);
        ram.addProperty("agent_jvm_total_mb", totalMem);
        ram.addProperty("agent_jvm_max_mb", maxMem);
        result.add("memory", ram);

        if (rconClient != null && rconClient.isConnected()) {
            try {
                String tpsOut = rconClient.sendCommand("tps");
                result.addProperty("rcon_tps", tpsOut);
                String listOut = rconClient.sendCommand("list");
                result.addProperty("rcon_players", listOut);
            } catch (Exception e) {
                result.addProperty("rcon_warning", "RCON подключен, но не удалось получить tps/list: " + e.getMessage());
            }
        } else {
            result.addProperty("server_status", "Minecraft сервер оффлайн или RCON не подключен");
        }

        return result;
    }

    private JsonObject collectStats() {
        JsonObject result = new JsonObject();

        // 1. TPS
        double[] tps = Bukkit.getTPS();
        JsonObject tpsObj = new JsonObject();
        tpsObj.addProperty("1m", Math.min(20.0, Math.round(tps[0] * 100.0) / 100.0));
        tpsObj.addProperty("5m", Math.min(20.0, Math.round(tps[1] * 100.0) / 100.0));
        tpsObj.addProperty("15m", Math.min(20.0, Math.round(tps[2] * 100.0) / 100.0));
        result.add("tps", tpsObj);

        // 2. MSPT (Paper API)
        try {
            double mspt = Bukkit.getAverageTickTime();
            result.addProperty("mspt", Math.round(mspt * 100.0) / 100.0);
        } catch (Throwable ignored) {}

        // 3. Память JVM
        Runtime runtime = Runtime.getRuntime();
        long maxMem = runtime.maxMemory() / (1024 * 1024);
        long totalMem = runtime.totalMemory() / (1024 * 1024);
        long freeMem = runtime.freeMemory() / (1024 * 1024);
        long usedMem = totalMem - freeMem;

        JsonObject ram = new JsonObject();
        ram.addProperty("used_mb", usedMem);
        ram.addProperty("total_mb", totalMem);
        ram.addProperty("max_mb", maxMem);
        result.add("memory", ram);

        // 4. Игроки онлайн
        JsonArray players = new JsonArray();
        for (Player p : Bukkit.getOnlinePlayers()) {
            JsonObject playerInfo = new JsonObject();
            playerInfo.addProperty("name", p.getName());
            playerInfo.addProperty("ping", p.getPing());
            playerInfo.addProperty("world", p.getWorld().getName());
            players.add(playerInfo);
        }
        result.addProperty("online_count", Bukkit.getOnlinePlayers().size());
        result.addProperty("max_players", Bukkit.getMaxPlayers());
        result.add("players", players);

        // 5. Миры
        JsonArray worlds = new JsonArray();
        for (World w : Bukkit.getWorlds()) {
            JsonObject worldInfo = new JsonObject();
            worldInfo.addProperty("name", w.getName());
            worldInfo.addProperty("loaded_chunks", w.getLoadedChunks().length);
            worldInfo.addProperty("entities_count", w.getEntityCount());
            worlds.add(worldInfo);
        }
        result.add("worlds", worlds);

        return result;
    }
}
