package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class DialogueTurnTest {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final Logger LOG = Logger.getLogger(DialogueTurnTest.class.getName());

    @TempDir Path temp;

    @Test
    void afterRestartAndOvernightTheSameDiscordDialogueRetainsTimeAndHistory() throws Exception {
        AgentConfig cfg = AgentConfig.fromMap(Map.of("agent", Map.of("dialogue_timezone", "Europe/Moscow")));
        FakeModel first = new FakeModel(cfg);
        AgentEngine engine = engine(first, cfg, "2026-03-01T20:59:00Z");
        DialogueTurn turn = engine.captureDialogueTurn("discord:a", "msg1");
        assertEquals(Instant.parse("2026-03-01T20:59:00Z"), turn.acceptedAt());
        assertEquals("тест", engine.processQueryWithResult("discord_same", "первое", "first", null, turn)
                .get(5, TimeUnit.SECONDS).content());

        FakeModel second = new FakeModel(cfg);
        AgentEngine resumed = engine(second, cfg, "2026-03-02T05:30:00Z");
        DialogueTurn accepted = resumed.captureDialogueTurn("discord:a", "msg2");
        assertEquals("тест", resumed.processQueryWithResult("discord_same", "продолжи", "renamed", null, accepted)
                .get(5, TimeUnit.SECONDS).content());
        assertEquals(4, second.last.size());
        String current = second.last.get(3).getAsJsonObject().get("content").getAsString();
        assertTrue(current.contains("2026-03-02 08:30:00 +03:00"));
        assertTrue(current.contains("вчера; прошло 8 ч 31 мин"));
        assertTrue(current.contains("предыдущий запрос этого автора в этом диалоге: 2026-03-01"));
        assertEquals(first.last.get(0), second.last.get(0), "Date must not change system prefix");
        for (var message : second.last) assertFalse(message.getAsJsonObject().has("_mattik_turn_v1"));
        assertFalse(second.last.toString().contains("msg2"), "source message key is app-only");

        var persisted = JsonParser.parseString(Files.readString(historyFile())).getAsJsonObject()
                .getAsJsonArray("discord_same").get(2).getAsJsonObject();
        assertEquals("[renamed]: продолжи", persisted.get("content").getAsString());
        assertEquals("msg2", persisted.getAsJsonObject("_mattik_turn_v1").get("source_message").getAsString());
    }

    @Test
    void legacyHistoryHasUnknownDateAndClearDoesNotRestoreIt() throws Exception {
        Files.createDirectories(historyFile().getParent());
        Files.writeString(historyFile(), """
                {"player_123":[{"role":"user","content":"legacy question"},{"role":"assistant","content":"legacy answer"}]}
                """);
        AgentConfig cfg = AgentConfig.fromMap(Map.of());
        FakeModel model = new FakeModel(cfg);
        AgentEngine engine = engine(model, cfg, "2026-03-01T03:00:00Z");
        engine.processQueryWithResult("player_123", "продолжи", "Player", null,
                engine.captureDialogueTurn("player_123", "")).get(5, TimeUnit.SECONDS);
        assertEquals("legacy question", model.last.get(1).getAsJsonObject().get("content").getAsString());
        assertTrue(model.last.get(3).getAsJsonObject().get("content").getAsString()
                .contains("предыдущий запрос в этом диалоге: время неизвестно"));
        engine.clearSession("player_123");
        AgentEngine restarted = engine(new FakeModel(cfg), cfg, "2026-03-02T03:00:00Z");
        assertEquals(0, restarted.getHistorySize("player_123"));
    }

    @Test
    void sharedChannelSeparatesPreviousAuthorFromPreviousThreadAndIgnoresClockRegression() {
        List<JsonObject> history = new ArrayList<>();
        history.add(turn("2026-03-01T20:58:00Z", "discord:a", history));
        history.add(turn("2026-03-01T20:59:00Z", "discord:b", history));
        JsonObject current = turn("2026-03-01T21:01:00Z", "discord:a", history);
        String wire = DialogueTurn.providerView(current, MOSCOW).get("content").getAsString();
        assertTrue(wire.contains("в этом диалоге: 2026-03-01 23:59:00 +03:00 (вчера; прошло 2 мин)"));
        assertTrue(wire.contains("этого автора в этом диалоге: 2026-03-01 23:58:00 +03:00 (вчера; прошло 3 мин)"));
        var regress = DialogueTurn.providerView(turn("2026-03-01T20:57:00Z", "discord:a", history), MOSCOW);
        assertTrue(regress.get("content").getAsString().contains("часы изменились"));
    }

    @Test
    void dstOverlapOffsetsDifferentButElapsedPositive() {
        var before = turn("2026-10-25T00:50:00Z", "discord:a", List.of());
        var after = turn("2026-10-25T01:10:00Z", "discord:a", List.of(before));
        var wire = DialogueTurn.providerView(after, ZoneId.of("Europe/Berlin")).get("content").getAsString();
        assertTrue(wire.contains("02:10:00 +01:00"));
        assertTrue(wire.contains("02:50:00 +02:00 (сегодня; прошло 20 мин)"));
    }

    @Test
    void historyBudgetRetainsCompleteRecentTurnsAndNeverClipsPersistedSource() {
        var history = new ArrayList<JsonObject>();
        for (int i = 0; i < 10; i++) {
            var user = msg("user", "u".repeat(9000));
            history.add(user);
            history.add(msg("assistant", "a".repeat(9000)));
        }
        var view = DialogueTurn.providerHistory(history, ZoneOffset.UTC, 200);
        assertFalse(view.isEmpty());
        assertEquals("user", view.getFirst().get("role").getAsString());
        assertEquals("assistant", view.getLast().get("role").getAsString());
        assertTrue(view.stream().mapToInt(x -> x.get("content").getAsString().length()).sum() <= 32_000);
        assertEquals(9000, history.getFirst().get("content").getAsString().length());
    }

    @Test
    void confirmedTigerWindowRetainsFullCrossTurnHistoryPastLegacyCaps() throws Exception {
        AgentConfig cfg = AgentConfig.fromMap(Map.of("agent", Map.of("mode", "tiger", "max_history_messages", 20)));
        FakeModel model = new FakeModel(cfg) {
            @Override public ModelLimits resolveModelLimits(AtomicBoolean signal, long deadline) {
                return new ModelLimits(393216, 1048576, 1048576, "verified_output");
            }
        };
        AgentEngine engine = engine(model, cfg, "2026-03-01T03:00:00Z");
        String longMessage = "first-" + "abc".repeat(3500) + "-tail-marker";
        for (int i = 0; i < 26; i++) {
            engine.processQueryWithResult("adaptive", i == 0 ? longMessage : "turn-" + i, "test", null,
                    engine.captureDialogueTurn("actor", "")).get(5, TimeUnit.SECONDS);
        }
        assertEquals(52, engine.getHistorySize("adaptive"));
        assertTrue(model.last.size() > 48, "verified context still used legacy message cap");
        assertTrue(model.last.get(1).getAsJsonObject().get("content").getAsString().contains(longMessage));
        for (var message : model.last) assertFalse(message.getAsJsonObject().has("_mattik_turn_v1"));

        AgentEngine resumed = engine(model, cfg, "2026-03-02T03:00:00Z");
        assertEquals(52, resumed.getHistorySize("adaptive"));
        resumed.processQueryWithResult("adaptive", "continue", "test", null,
                resumed.captureDialogueTurn("actor", "")).get(5, TimeUnit.SECONDS);
        assertTrue(model.last.get(1).getAsJsonObject().get("content").getAsString().contains(longMessage));
    }

    @Test
    void missingMetadataRetainsConfiguredLegacyHistory() throws Exception {
        AgentConfig cfg = AgentConfig.fromMap(Map.of("agent", Map.of("mode", "tiger", "max_history_messages", 4)));
        FakeModel model = new FakeModel(cfg);
        AgentEngine engine = engine(model, cfg, "2026-03-01T03:00:00Z");
        for (int i = 0; i < 6; i++) {
            engine.processQueryWithResult("legacy", "question-" + i, "test", null,
                    engine.captureDialogueTurn("actor", "")).get(5, TimeUnit.SECONDS);
        }
        assertEquals(4, engine.getHistorySize("legacy"));
        assertEquals(6, model.last.size()); // system + two complete pairs + current user
    }

    @Test
    void adaptiveHistoryKeepsOnlyWholePairsWhenBudgetIsReached() {
        var history = new ArrayList<JsonObject>();
        for (int i = 0; i < 3; i++) {
            history.add(msg("user", "u".repeat(10000)));
            history.add(msg("assistant", "a".repeat(10000)));
        }
        var view = DialogueTurn.adaptiveProviderHistory(history, ZoneOffset.UTC, 6000, 100000);
        assertEquals(2, view.size());
        assertEquals(10000, view.getFirst().get("content").getAsString().length());
        assertEquals("assistant", view.getLast().get("role").getAsString());
        DialogueTurn.trimAdaptiveHistory(history, ZoneOffset.UTC, 6000);
        assertEquals(2, history.size());
    }
    @Test
    void explicitZoneRequiredAndUnsupportedZoneFallsBack() {
        assertEquals(ZoneId.of("UTC"), AgentConfig.fromMap(Map.of()).getDialogueZone());
        assertEquals(ZoneId.of("UTC"), AgentConfig.fromMap(Map.of("agent", Map.of("dialogue_timezone", "not/aZone"))).getDialogueZone());
    }

    private Path historyFile() { return temp.resolve("plugins/MattikAgent/sessions.json"); }

    private AgentEngine engine(FakeModel model, AgentConfig config, String time) {
        return new AgentEngine(model, new ToolRegistry(), config, LOG, temp.toFile(), null,
                Clock.fixed(Instant.parse(time), ZoneOffset.UTC));
    }

    private static JsonObject turn(String at, String actor, List<JsonObject> prior) {
        return new DialogueTurn(Instant.parse(at), actor, "").attach(msg("user", "body"), prior);
    }

    private static JsonObject msg(String role, String value) {
        var msg = new JsonObject();
        msg.addProperty("role", role);
        msg.addProperty("content", value);
        return msg;
    }

    private static class FakeModel extends LLMClient {
        private JsonArray last;
        FakeModel(AgentConfig cfg) { super(cfg, LOG); }

        @Override public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice, AtomicBoolean signal) {
            last = messages.deepCopy();
            return new LLMResponse("тест", List.of(), msg("assistant", "тест"));
        }
    }
}
