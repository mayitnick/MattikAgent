package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class ExecuteCommandTool implements AgentTool {

    private final Plugin plugin;
    private final RconClient rconClient;

    public ExecuteCommandTool(Plugin plugin) {
        this(plugin, null);
    }

    public ExecuteCommandTool(RconClient rconClient) {
        this(null, rconClient);
    }

    public ExecuteCommandTool(Plugin plugin, RconClient rconClient) {
        this.plugin = plugin;
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "execute_command";
    }

    @Override
    public String getDescription() {
        return "Выполняет команду на сервере от имени консоли (например: 'whitelist add Steve', 'weather clear', 'save-all', 'plugins'). При работе через Paper выполняется на главном потоке тика; в Standalone CLI передается на живой сервер через RCON.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject cmdProp = new JsonObject();
        cmdProp.addProperty("type", "string");
        cmdProp.addProperty("description", "Команда для выполнения (без ведущего слэша '/')");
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

        final String finalCommand = command;

        // 1. Если запущен внутри Paper/Bukkit сервера
        boolean bukkitAvailable = false;
        try {
            bukkitAvailable = Bukkit.getServer() != null && plugin != null && plugin.isEnabled();
        } catch (Throwable ignored) {}

        if (bukkitAvailable) {
            DispatchOutcome outcome = dispatchBukkitCommand(plugin, null, finalCommand);

            JsonObject cmdResult = new JsonObject();
            cmdResult.addProperty("success", outcome.dispatched());
            cmdResult.addProperty("command", finalCommand);
            cmdResult.addProperty("output", outcome.output().isEmpty() ? "(команда выполнена без вывода в консоль)" : outcome.output());
            cmdResult.addProperty("message", !outcome.dispatched()
                    ? "Сервер не принял команду (возможно, команда неизвестна или аргументы некорректны)."
                    : outcome.output().isEmpty()
                    ? "Команда '" + finalCommand + "' принята сервером."
                    : "Результат выполнения команды '" + finalCommand + "':\n" + outcome.output());
            return cmdResult;
        }

        // 2. Если Bukkit недоступен, но настроен RCON (Standalone CLI режим)
        if (rconClient != null) {
            try {
                String rconOutput = rconClient.sendCommand(finalCommand);
                JsonObject rconResult = new JsonObject();
                rconResult.addProperty("success", true);
                rconResult.addProperty("command", finalCommand);
                rconResult.addProperty("source", "rcon");
                rconResult.addProperty("output", rconOutput.isEmpty() ? "(команда выполнена через RCON без вывода)" : rconOutput);
                rconResult.addProperty("message", "Результат RCON выполнения:\n" + rconOutput);
                return rconResult;
            } catch (Exception e) {
                JsonObject err = new JsonObject();
                err.addProperty("success", false);
                err.addProperty("command", finalCommand);
                err.addProperty("error", "Не удалось выполнить команду через RCON: " + e.getMessage());
                return err;
            }
        }

        // 3. Сервер оффлайн
        JsonObject offline = new JsonObject();
        offline.addProperty("success", false);
        offline.addProperty("command", finalCommand);
        offline.addProperty("error", "Сервер Minecraft недоступен (Standalone режим без активного RCON соединения). Команда не выполнена.");
        return offline;
    }

    public record DispatchOutcome(boolean dispatched, String output) {}

    public static DispatchOutcome dispatchBukkitCommand(Plugin plugin, File serverRoot, String command) throws Exception {
        String cleanCmd = command != null ? command.trim() : "";
        if (cleanCmd.startsWith("/")) {
            cleanCmd = cleanCmd.substring(1);
        }
        final String finalCommand = cleanCmd;

        File latestLog = resolveLatestLogFile(plugin, serverRoot);
        long logOffsetBefore = (latestLog != null && latestLog.exists()) ? latestLog.length() : -1L;

        CompletableFuture<Boolean> dispatchedFuture = new CompletableFuture<>();
        CapturingConsoleSender capturingSender = new CapturingConsoleSender();
        Runnable dispatch = () -> {
            try {
                boolean dispatched = Bukkit.dispatchCommand(capturingSender, finalCommand);
                dispatchedFuture.complete(dispatched);
            } catch (Throwable t) {
                dispatchedFuture.completeExceptionally(t);
            }
        };

        if (Bukkit.isPrimaryThread()) {
            dispatch.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, dispatch);
        }

        boolean dispatched = dispatchedFuture.get(30, TimeUnit.SECONDS);
        String output = capturingSender.getOutputJoined();

        if (output.isEmpty() && !Bukkit.isPrimaryThread()) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            output = capturingSender.getOutputJoined();
            if (output.isEmpty() && logOffsetBefore >= 0) {
                output = readAppendedLogTail(latestLog, logOffsetBefore);
            }
        }
        return new DispatchOutcome(dispatched, output);
    }

    private static File resolveLatestLogFile(Plugin plugin, File serverRoot) {
        if (serverRoot != null) {
            return new File(serverRoot, "logs/latest.log");
        }
        try {
            if (plugin != null && plugin.getDataFolder() != null) {
                File pluginsDir = plugin.getDataFolder().getAbsoluteFile().getParentFile();
                if (pluginsDir != null && pluginsDir.getParentFile() != null) {
                    return new File(pluginsDir.getParentFile(), "logs/latest.log");
                }
            }
        } catch (Throwable ignored) {}
        return new File("logs/latest.log");
    }

    private static String readAppendedLogTail(File logFile, long offsetBefore) {
        if (logFile == null || !logFile.exists() || !logFile.isFile()) return "";
        long len = logFile.length();
        if (len <= offsetBefore) return "";
        long maxRead = 8192L;
        long bytesToRead = Math.min(len - offsetBefore, maxRead);
        try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            raf.seek(offsetBefore);
            byte[] buf = new byte[(int) bytesToRead];
            raf.readFully(buf);
            String appended = new String(buf, StandardCharsets.UTF_8).trim();
            if (appended.length() > 4000) {
                appended = appended.substring(0, 4000) + "\n... [вывод усечён]";
            }
            return appended;
        } catch (Exception ignored) {
            return "";
        }
    }
}
