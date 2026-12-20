package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

public class PlayerActionTool implements AgentTool {

    private final Plugin plugin;
    private final RconClient rconClient;

    public PlayerActionTool(Plugin plugin) {
        this(plugin, null);
    }

    public PlayerActionTool(RconClient rconClient) {
        this(null, rconClient);
    }

    public PlayerActionTool(Plugin plugin, RconClient rconClient) {
        this.plugin = plugin;
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "player_action";
    }

    @Override
    public String getDescription() {
        return "Выполняет действие над онлайн-игроком: 'message' (личное сообщение в чат), 'title' (всплывающий экранный заголовок), 'kick' (кик с сервера), 'teleport_spawn' (телепортация на спавн).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject playerProp = new JsonObject();
        playerProp.addProperty("type", "string");
        playerProp.addProperty("description", "Никнейм игрока");
        properties.add("player", playerProp);

        JsonObject actionProp = new JsonObject();
        actionProp.addProperty("type", "string");
        actionProp.addProperty("description", "Тип действия: 'message', 'title', 'kick', 'teleport_spawn'");
        properties.add("action", actionProp);

        JsonObject textProp = new JsonObject();
        textProp.addProperty("type", "string");
        textProp.addProperty("description", "Текст сообщения или причина кика (для 'message', 'title', 'kick')");
        properties.add("text", textProp);

        schema.add("properties", properties);

        com.google.gson.JsonArray required = new com.google.gson.JsonArray();
        required.add("player");
        required.add("action");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String playerName = args.has("player") ? args.get("player").getAsString() : "";
        String action = args.has("action") ? args.get("action").getAsString().toLowerCase() : "";
        String text = args.has("text") ? args.get("text").getAsString() : "";

        if (playerName.isBlank() || action.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметры 'player' и 'action' обязательны.");
            return result;
        }

        boolean bukkitAvailable = false;
        try {
            bukkitAvailable = Bukkit.getServer() != null && plugin != null && plugin.isEnabled();
        } catch (Throwable ignored) {}

        if (bukkitAvailable) {
            if (Bukkit.isPrimaryThread()) {
                executePlayerActionBukkit(playerName, action, text, result);
                return result;
            }

            CompletableFuture<JsonObject> future = new CompletableFuture<>();
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    executePlayerActionBukkit(playerName, action, text, result);
                    future.complete(result);
                } catch (Exception e) {
                    result.addProperty("success", false);
                    result.addProperty("error", e.getMessage());
                    future.complete(result);
                }
            });

            try {
                return future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                result.addProperty("success", false);
                result.addProperty("error", "Таймаут выполнения действия над игроком: " + e.getMessage());
                return result;
            }
        }

        // Standalone режим через RCON
        if (rconClient != null && rconClient.isConnected()) {
            try {
                String cmd = switch (action) {
                    case "message" -> "tell " + playerName + " [MattikAgent] " + text;
                    case "title" -> "title " + playerName + " title {\"text\":\"" + text + "\"}";
                    case "kick" -> "kick " + playerName + " " + text;
                    case "teleport_spawn" -> "spawn " + playerName;
                    default -> "";
                };
                if (cmd.isEmpty()) {
                    result.addProperty("success", false);
                    result.addProperty("error", "Неизвестное действие: " + action);
                    return result;
                }
                String rconResp = rconClient.sendCommand(cmd);
                result.addProperty("success", true);
                result.addProperty("message", "Действие выполнено через RCON: " + rconResp);
                return result;
            } catch (Exception e) {
                result.addProperty("success", false);
                result.addProperty("error", "RCON ошибка: " + e.getMessage());
                return result;
            }
        }

        result.addProperty("success", false);
        result.addProperty("error", "Сервер оффлайн (Standalone режим без RCON).");
        return result;
    }

    private void executePlayerActionBukkit(String playerName, String action, String text, JsonObject result) {
        Player player = Bukkit.getPlayerExact(playerName);
        if (player == null || !player.isOnline()) {
            result.addProperty("success", false);
            result.addProperty("error", "Игрок '" + playerName + "' не найден онлайн на сервере.");
            return;
        }

        switch (action) {
            case "message" -> {
                player.sendMessage(Component.text("§6[MattikAgent] §f" + text));
                result.addProperty("success", true);
                result.addProperty("message", "Сообщение отправлено игроку " + playerName);
            }
            case "title" -> {
                Title title = Title.title(
                        Component.text(text),
                        Component.empty(),
                        Title.Times.times(Duration.ofMillis(500), Duration.ofSeconds(3), Duration.ofMillis(500))
                );
                player.showTitle(title);
                result.addProperty("success", true);
                result.addProperty("message", "Title показан игроку " + playerName);
            }
            case "kick" -> {
                player.kick(Component.text(text.isBlank() ? "Вы были отключены администратором." : text));
                result.addProperty("success", true);
                result.addProperty("message", "Игрок " + playerName + " кикнут.");
            }
            case "teleport_spawn" -> {
                player.teleport(player.getWorld().getSpawnLocation());
                result.addProperty("success", true);
                result.addProperty("message", "Игрок телепортирован на спавн.");
            }
            default -> {
                result.addProperty("success", false);
                result.addProperty("error", "Неизвестное действие: " + action);
            }
        }
    }
}
