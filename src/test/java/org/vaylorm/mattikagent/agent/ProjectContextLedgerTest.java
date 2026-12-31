package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import org.vaylorm.mattikagent.tools.impl.GrepFilesTool;
import org.vaylorm.mattikagent.tools.impl.ReadConfigTool;
import org.vaylorm.mattikagent.tools.impl.SearchFilesTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ProjectContextLedgerTest {
    @TempDir Path temp;
    private static final Logger LOG = Logger.getAnonymousLogger();
    private static final String CONSTRAINT = "Initial project decision: NEVER destroy the moon shrine; maintain the bronze rim.";
    private static final String VERSION = "sha256:" + "a".repeat(64);

    private AgentConfig config() {
        return AgentConfig.fromMap(Map.of(
                "agent", Map.of("mode", "economy", "max_history_messages", 20),
                "llm", Map.of("step_delay_ms", 0),
                "security", Map.of("allowed_directories", List.of("plugins"))));
    }

    private static LLMResponse text(String text) {
        JsonObject raw = new JsonObject();
        raw.addProperty("role", "assistant");
        raw.addProperty("content", text);
        return new LLMResponse(text, List.of(), raw, 10, 5, 15, 0, false, "stop");
    }

    private static LLMResponse calls(String id, String path) {
        JsonObject a = new JsonObject(); a.addProperty("path", path);
        JsonObject raw = new JsonObject(); raw.addProperty("role", "assistant");
        return new LLMResponse("", List.of(new LLMResponse.ToolCall(id, "read_config", a.toString())),
                raw, 10, 5, 15, 0, false, "tool_calls");
    }

    private static final class RecordingModel extends LLMClient {
        final List<JsonArray> seen = new ArrayList<>();
        private final boolean inspectFirst;
        RecordingModel(AgentConfig cfg, boolean inspectFirst) {
            super(cfg, LOG); this.inspectFirst = inspectFirst;
        }
        @Override public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice, AtomicBoolean signal) {
            seen.add(messages.deepCopy());
            if (inspectFirst && seen.size() == 1) return calls("read1", "plugins/artifact.yml");
            if (inspectFirst && seen.size() == 2) return text("SYNTHETIC_OLD_MODEL_CLAIM");
            return text("Understood.");
        }
    }

    @Test void actualAgentDialogueRecallsOldConstraintAndFileReceiptAfterTrimAndRestart() throws Exception {
        AgentConfig cfg = config();
        Files.createDirectories(temp.resolve("plugins"));
        Files.writeString(temp.resolve("plugins/artifact.yml"), "name: moon\n");
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ReadConfigTool(new SecurityManager(temp.toFile(), cfg)));
        RecordingModel first = new RecordingModel(cfg, true);
        AgentEngine engine = new AgentEngine(first, tools, cfg, LOG, temp.toFile(), null);
        String session = "discord_channel_one";
        List<String> phases = new ArrayList<>();
        try {
            var r = engine.processQueryWithResult(session, CONSTRAINT, "Admin", (phase, steps) -> phases.add(phase),
                    engine.captureDialogueTurn("discord:admin-a", "source-private-a")).get(5, TimeUnit.SECONDS);
            assertEquals(1, r.steps().size());
            assertTrue(r.steps().getFirst().success());
            for (int i = 0; i < 13; i++) {
                engine.processQueryWithResult(session, "Design detail number " + i, "Admin", null,
                        engine.captureDialogueTurn("discord:admin-a", "detail-" + i)).get(5, TimeUnit.SECONDS);
            }
            assertEquals(20, engine.getHistorySize(session));
            assertEquals(14, engine.getProjectContextSummary(session).retainedUserTurns());
            assertEquals(1, engine.getProjectContextSummary(session).historicalReceipts());
        } finally { engine.shutdown(); }

        RecordingModel resumed = new RecordingModel(cfg, false);
        AgentEngine after = new AgentEngine(resumed, tools, cfg, LOG, temp.toFile(), null);
        try {
            // Different admin in the same shared channel retains provenance without raw source ids in provider prompt.
            after.processQueryWithResult(session, "Continue the moon shrine project", "Other admin", (phase, steps) -> phases.add(phase),
                    after.captureDialogueTurn("discord:admin-b", "source-private-b")).get(5, TimeUnit.SECONDS);
            String prompt = resumed.seen.getLast().toString();
            assertTrue(prompt.contains(CONSTRAINT), "the first explicit user intent survived 20-message trim");
            assertTrue(prompt.contains("historical_admin_request"));
            assertTrue(prompt.contains("another_admin_in_same_session"));
            assertTrue(prompt.contains("plugins/artifact.yml"));
            assertTrue(prompt.contains("sha256:"));
            assertTrue(prompt.contains("read_observed"));
            assertTrue(prompt.contains("past tool observations only"));
            assertFalse(prompt.contains("source-private-a"));
            assertFalse(prompt.contains("SYNTHETIC_OLD_MODEL_CLAIM"));
            assertTrue(phases.stream().anyMatch(p -> p.contains("14 запросов") && p.contains("1 файловых свидетельств")));
            after.processQueryWithResult("discord_other_channel", "What did I decide?", "Other admin", null,
                    after.captureDialogueTurn("discord:admin-b", "")).get(5, TimeUnit.SECONDS);
            assertFalse(resumed.seen.getLast().toString().contains(CONSTRAINT));
            after.clearSession(session);
            assertEquals(0, after.getProjectContextSummary(session).retainedUserTurns());
        } finally { after.shutdown(); }
        RecordingModel cleared = new RecordingModel(cfg, false);
        AgentEngine restarted = new AgentEngine(cleared, tools, cfg, LOG, temp.toFile(), null);
        try {
            restarted.processQueryWithResult(session, "What did I decide?", "Admin", null).get(5, TimeUnit.SECONDS);
            assertFalse(cleared.seen.getLast().toString().contains(CONSTRAINT));
            assertFalse(cleared.seen.getLast().toString().contains("plugins/artifact.yml"));
        } finally { restarted.shutdown(); }
    }

    @Test void clearWinsOverLateTaskAndDoesNotResurrectProjectContext() throws Exception {
        AgentConfig cfg = config();
        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        LLMClient model = new LLMClient(cfg, LOG) {
            @Override public LLMResponse chat(JsonArray messages, JsonArray tools, String choice, AtomicBoolean signal) {
                providerEntered.countDown();
                try { proceed.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return text("Acknowledged.");
            }
        };
        AgentEngine engine = new AgentEngine(model, new ToolRegistry(), cfg, LOG, temp.toFile(), null);
        try {
            var result = engine.processQueryWithResult("session", CONSTRAINT, "Admin", null);
            assertTrue(providerEntered.await(5, TimeUnit.SECONDS));
            engine.clearSession("session");
            proceed.countDown();
            result.get(5, TimeUnit.SECONDS);
            assertEquals(0, engine.getHistorySize("session"));
            assertEquals(0, engine.getProjectContextSummary("session").retainedUserTurns());
        } finally { proceed.countDown(); engine.shutdown(); }
        RecordingModel next = new RecordingModel(cfg, false);
        AgentEngine restarted = new AgentEngine(next, new ToolRegistry(), cfg, LOG, temp.toFile(), null);
        try {
            restarted.processQueryWithResult("session", "New request", "Admin", null).get(5, TimeUnit.SECONDS);
            assertFalse(next.seen.getLast().toString().contains(CONSTRAINT));
        } finally { restarted.shutdown(); }
    }

    @Test void boundedStorageAndPromptKeepFirstUserIntentAndDoNotStoreToolContents() throws Exception {
        ProjectContextLedger ledger = new ProjectContextLedger(temp, LOG);
        DialogueTurn turn = new DialogueTurn(Instant.EPOCH, "admin-owner", "private-source-id");
        ledger.recall("owner", "", "admin-owner", List.of(), List.of());
        JsonObject r = new JsonObject(); r.addProperty("path", "plugins/artifact.yml");
        r.addProperty("version", VERSION); r.addProperty("success", true);
        r.addProperty("content", "RAW_TOOL_SECRET");
        ledger.complete("owner", "task-0", turn, CONSTRAINT, "DONE",
                List.of(ProjectContextLedger.fileReceipt("task-0", "read_config", "plugins/artifact.yml", r, true, Instant.EPOCH)));
        for (int i = 1; i < 75; i++) {
            ledger.complete("owner", "task-" + i, turn, "update " + i + " " + "<".repeat(3500) + "\napi_key=SECRET_VALUE", "DONE", List.of());
        }
        ProjectContextLedger.Recall recalled = ledger.recall("owner", "moon shrine", "admin-owner", List.of(), List.of());
        assertTrue(recalled.summary().retainedUserTurns() <= 64);
        assertTrue(recalled.prompt().length() <= 12000);
        assertTrue(recalled.prompt().contains(CONSTRAINT));
        assertFalse(recalled.prompt().contains("RAW_TOOL_SECRET"));
        assertFalse(recalled.prompt().contains("SECRET_VALUE"));
        assertFalse(recalled.prompt().contains("private-source-id"));
        Path store = temp.resolve("plugins/MattikAgent/project-context");
        Path file;
        try (var files = Files.list(store)) { file = files.findFirst().orElseThrow(); }
        assertTrue(Files.size(file) <= 192 * 1024);
        String stored = Files.readString(file);
        assertFalse(stored.contains("RAW_TOOL_SECRET"));
        assertFalse(stored.contains("SECRET_VALUE"));
        assertTrue(stored.contains("private-source-id"), "provenance remains local");
        ProjectContextLedger restarted = new ProjectContextLedger(temp, LOG);
        assertTrue(restarted.recall("owner", "shrine", "admin-owner", List.of(), List.of()).prompt().contains(CONSTRAINT));
        assertTrue(restarted.recall("stranger", "shrine", "other", List.of(), List.of()).prompt().isEmpty());
    }

    @Test void genericToolsCannotSeeOrMutateAnyManagedProjectAndSessionFiles() throws Exception {
        AgentConfig cfg = config();
        SecurityManager security = new SecurityManager(temp.toFile(), cfg);
        Path dir = Files.createDirectories(temp.resolve("plugins/MattikAgent/project-context"));
        Files.writeString(dir.resolve("other.json"), "private needle");
        Files.writeString(temp.resolve("plugins/MattikAgent/sessions.json"), "private needle");
        Files.writeString(temp.resolve("plugins/MattikAgent/.sessions-42.tmp"), "private needle");
        Files.writeString(temp.resolve("plugins/public.yml"), "needle visible");
        for (String p : List.of("plugins/MattikAgent/project-context", "plugins/MattikAgent/project-context/other.json",
                "plugins/MattikAgent/sessions.json", "plugins/MattikAgent/.sessions-42.tmp")) {
            assertThrows(SecurityException.class, () -> security.validateAndResolvePath(p));
            assertThrows(SecurityException.class, () -> security.validateAndResolveMutationPath(p));
        }
        JsonObject query = new JsonObject(); query.addProperty("path", "plugins"); query.addProperty("query", "needle");
        String grep = new GrepFilesTool(security, temp.toFile()).execute(query).toString();
        assertTrue(grep.contains("visible"));
        assertFalse(grep.contains("private needle"));
        JsonObject s = new JsonObject(); s.addProperty("path", "plugins"); s.addProperty("pattern", "*");
        String search = new SearchFilesTool(security, temp.toFile()).execute(s).toString();
        assertFalse(search.contains("project-context"));
        assertFalse(search.contains("sessions.json"));
        assertFalse(search.contains(".sessions-42"));
    }

    @Test void missionBriefPreservesIntentRequirementsRevisionAndIncompleteWorkThroughFillerAndRestart() {
        ProjectContextLedger ledger = new ProjectContextLedger(temp, LOG);
        DialogueTurn author = new DialogueTurn(Instant.EPOCH, "admin-owner", "private-1");
        DialogueTurn collaborator = new DialogueTurn(Instant.EPOCH.plusSeconds(5), "admin-colleague", "private-2");
        String origin = "Create a sanctuary for wandering adventurers.";
        String oldDecision = "Only use crimson banners.";
        String constraint = "Never modify the existing teleportation coordinates.";
        String revision = "Instead use blue banners; crimson is obsolete.";
        String next = "Later add three optional exploration clues.";
        String unfinished = "Design a welcoming merchant.";
        ledger.complete("mission", "greeting", author, "Привет!", "DONE", List.of());
        ledger.complete("mission", "origin", author, origin, "DONE", List.of());
        ledger.complete("mission", "design", author, oldDecision, "DONE", List.of());
        ledger.complete("mission", "constraint", author, constraint, "DONE", List.of());
        ledger.complete("mission", "revision", collaborator, revision, "DONE", List.of());
        ledger.complete("mission", "future", author, next, "DONE", List.of());
        ledger.complete("mission", "unfinished", author, unfinished, "LIMITED", List.of());
        for (int i = 0; i < 80; i++) {
            ledger.complete("mission", "filler-" + i, author, "Ordinary note " + i + " " + "x".repeat(900), "DONE", List.of());
        }
        ProjectContextLedger restart = new ProjectContextLedger(temp, LOG);
        var recalled = restart.recall("mission", "continue", "admin-owner", List.of(), List.of());
        String prompt = recalled.prompt();
        int start = prompt.indexOf("[Mission continuity:");
        int end = prompt.indexOf("[End mission continuity]");
        assertTrue(start >= 0 && end > start);
        String brief = prompt.substring(start, end);
        assertTrue(brief.contains(origin));
        assertTrue(brief.contains(constraint));
        assertTrue(brief.contains(revision));
        assertTrue(brief.contains(next));
        assertTrue(brief.contains(unfinished));
        assertTrue(brief.contains("LIMITED"));
        assertTrue(brief.contains("possible_revision"));
        assertTrue(brief.contains("another_admin_in_same_session"));
        assertTrue(brief.contains("not confirmed current requirements"));
        assertTrue(brief.contains("current request takes precedence"));
        assertTrue(brief.indexOf(oldDecision) < brief.indexOf(revision));
        assertFalse(brief.contains("private-2"));
        assertTrue(brief.length() <= 3800);
        assertTrue(prompt.length() <= 12000);
        assertTrue(restart.recall("unrelated", "continue", "admin-owner", List.of(), List.of()).prompt().isEmpty());
        restart.clear("mission");
        assertTrue(new ProjectContextLedger(temp, LOG).recall("mission", "continue", "admin-owner", List.of(), List.of()).prompt().isEmpty());
    }

    @Test void russianExplicitConstraintsSurviveStoragePressureAndLatestCorrectionDoesNotDependOnRelevance() {
        ProjectContextLedger ledger = new ProjectContextLedger(temp, LOG);
        DialogueTurn turn = new DialogueTurn(Instant.EPOCH, "owner", "source");
        String requirement = "Важно: никогда не трогай старую башню.";
        String revision = "Теперь используй зелёные фонари вместо красных.";
        ledger.complete("ru", "origin", turn, "Сделай деревню для путешественников.", "DONE", List.of());
        ledger.complete("ru", "constraint", turn, requirement, "DONE", List.of());
        ledger.complete("ru", "revision", turn, revision, "DONE", List.of());
        for (int i = 0; i < 80; i++)
            ledger.complete("ru", "detail-" + i, turn, "Деталь номер " + i + " " + "x".repeat(850), "DONE", List.of());
        String prompt = new ProjectContextLedger(temp, LOG).recall("ru", "Сделай портал", "owner", List.of(), List.of()).prompt();
        String brief = prompt.substring(prompt.indexOf("[Mission continuity:"), prompt.indexOf("[End mission continuity]"));
        assertTrue(brief.contains(requirement));
        assertTrue(brief.contains(revision));
        assertTrue(brief.contains("possible_requirement_or_decision"));
        assertTrue(brief.contains("possible_revision"));
    }
}
