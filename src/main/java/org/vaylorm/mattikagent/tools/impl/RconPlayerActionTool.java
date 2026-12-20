package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;

/**
 * Действия над игроками через RCON в Standalone CLI режиме.
 */
public class RconPlayerActionTool implements AgentTool {

    private final RconClient rconClient;

    public RconPlayerActionTool(RconClient rconClient) {
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "player_action";
    }

    @Override
    public String getDescription() {
        return "Выполняет действие над онлайн-игроком через RCON: 'message', 'title', 'kick', 'teleport_spawn'.";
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
        textProp.addProperty("description", "Текст сообщения или причина");
        properties.add("text", textProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("player");
        required.add("action");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        if (rconClient == null) {
            result.addProperty("success", false);
            result.addProperty("error", "RCON не настроен или сервер оффлайн.");
            return result;
        }

        String player = args.has("player") ? args.get("player").getAsString() : "";
        String action = args.has("action") ? args.get("action").getAsString().toLowerCase() : "";
        String text = args.has("text") ? args.get("text").getAsString() : "";

        if (player.isBlank() || action.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметры 'player' и 'action' обязательны.");
            return result;
        }

        try {
            String cmd = switch (action) {
                case "message" -> "tell " + player + " [MattikAgent] " + text;
                case "title" -> "title " + player + " title {\"text\":\"" + text + "\"}";
                case "kick" -> "kick " + player + " " + text;
                case "teleport_spawn" -> "spawn " + player;
                default -> "";
            };

            if (cmd.isEmpty()) {
                result.addProperty("success", false);
                result.addProperty("error", "Неизвестное действие: " + action);
                return result;
            }

            String resp = rconClient.sendCommand(cmd);
            result.addProperty("success", true);
            result.addProperty("message", "Действие над " + player + " выполнено: " + resp);
            return result;
        } catch (Exception e) {
            result.addProperty("success", false);
            result.addProperty("error", "RCON ошибка: " + e.getMessage());
            return result;
        }
    }
}
