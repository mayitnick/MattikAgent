package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.diagnostics.AgentDebugLogger;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import org.vaylorm.mattikagent.tools.impl.EditFileTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ReActEngineIntegrationTest {
    @TempDir Path temp;
    private static final Logger LOG = Logger.getAnonymousLogger();

    private AgentConfig cfg(Map<String,Object> limits) {
        return AgentConfig.fromMap(Map.of(
                "llm", Map.of("step_delay_ms", 0),
                "agent", Map.of("mode", "economy", "react", limits),
                "security", Map.of("allowed_directories", List.of("plugins"))));
    }

    private static final class FakeModel extends LLMClient {
        final List<LLMResponse> sequence;
        final AtomicInteger requests = new AtomicInteger();
        final List<JsonArray> seen = new ArrayList<>();
        final List<JsonArray> seenTools = new ArrayList<>();
        FakeModel(AgentConfig cfg, List<LLMResponse> sequence) {
            super(cfg, LOG);
            this.sequence = sequence;
        }
        @Override public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice, AtomicBoolean signal)
                throws IOException {
            seen.add(messages.deepCopy());
            seenTools.add(tools.deepCopy());
            int i = requests.getAndIncrement();
            if (i >= sequence.size()) throw new IOException("Synthetic provider failure");
            // Prove the engine never sent an orphaned tool result, and stayed within budget.
            ReActContextBudget.boundMessages(messages, tools, 180_000);
            return sequence.get(i);
        }
    }

    private static LLMResponse reply(String text, String finish, List<LLMResponse.ToolCall> calls, long prompt, long completion) {
        JsonObject raw = new JsonObject();
        raw.addProperty("role", "assistant");
        raw.addProperty("content", text);
        return new LLMResponse(text, calls, raw, prompt, completion, prompt + completion, 0, false, finish);
    }
    private static LLMResponse text(String text) { return reply(text, "stop", List.of(), 10, 5); }
    private static LLMResponse.ToolCall call(String id, String name, JsonObject args) {
        return new LLMResponse.ToolCall(id, name, args.toString());
    }
    private static JsonObject args(String... fields) {
        JsonObject obj = new JsonObject();
        for (int i = 0; i < fields.length; i += 2) obj.addProperty(fields[i], fields[i + 1]);
        return obj;
    }
    private static AgentTool tool(String name, Function<JsonObject,JsonObject> action) {
        return new AgentTool() {
            public String getName() { return name; }
            public String getDescription() { return "Synthetic tool"; }
            public JsonObject getParametersSchema() {
                JsonObject schema = new JsonObject();
                schema.addProperty("type", "object");
                return schema;
            }
            public JsonObject execute(JsonObject input) { return action.apply(input); }
        };
    }
    private static JsonObject success() {
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        return result;
    }

    @Test void truncatedBatchOf34NeverMutatesAnything() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger mutations = new AtomicInteger();
        registry.register(tool("edit_file", a -> { mutations.incrementAndGet(); return success(); }));
        List<LLMResponse.ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < 33; i++) calls.add(call("c"+i, "edit_file", args("path","plugins/test"+i+".yml")));
        calls.add(new LLMResponse.ToolCall("broken", "edit_file", "{\"path\":\"truncated"));
        FakeModel llm = new FakeModel(cfg, List.of(reply("", "length", calls, 100, 30),
                text("Не удалось внести изменения. Нужен меньший пакет.")));
        AgentEngine engine = new AgentEngine(llm, registry, cfg, LOG, temp.toFile(), null);
        QueryResult result = engine.processQueryWithResult("test","Сделай 34 правки","user",null).get(5, TimeUnit.SECONDS);
        assertEquals(0, mutations.get());
        assertTrue(result.steps().isEmpty());
        assertEquals(2, llm.requests.get());
        assertFalse(llm.seen.get(1).toString().contains("tool_call_id"));
        assertEquals(145, result.totalTokens());
    }

    @Test void twoEditsInOneModelBatchSurviveReadback() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        Path file = Files.createDirectories(temp.resolve("plugins")).resolve("test.yml");
        Files.writeString(file, "first: old\nsecond: old\n");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new EditFileTool(new SecurityManager(temp.toFile(), cfg),
                new BackupManager(temp.toFile(),"backups/agent",true, LOG), null));
        FakeModel llm = new FakeModel(cfg, List.of(reply("", "tool_calls", List.of(
                call("a","edit_file",args("path","plugins/test.yml","old_text","first: old","new_text","first: new")),
                call("b","edit_file",args("path","plugins/test.yml","old_text","second: old","new_text","second: new"))
                ), 40, 20), text("Файл изменён. Работу в игре ещё не проверял.")));
        AgentEngine engine = new AgentEngine(llm, registry, cfg, LOG,temp.toFile(),null);
        QueryResult result = engine.processQueryWithResult("test","Измени обе строки","user",null).get(5,TimeUnit.SECONDS);
        assertEquals("first: new\nsecond: new\n", Files.readString(file));
        assertEquals(2, result.steps().size());
        assertTrue(result.steps().stream().allMatch(ActionStep::success));
        assertEquals(2, llm.requests.get());
    }

    @Test void unsupportedActionClaimCannotBecomeSuccessfulFinal() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        FakeModel llm = new FakeModel(cfg, List.of(text("Готово, исправила!"), text("Я исправил ошибку.")));
        AgentEngine engine = new AgentEngine(llm,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        QueryResult result=engine.processPlayerQuery("test","Исправь конфиг","user",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
        assertTrue(result.content().contains("Не удалось подтвердить"));
        assertEquals(0,result.steps().size());
        assertEquals(2,llm.requests.get());
    }

    @Test void unsupportedClaimCanRecoverWithRealToolUse() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger mutations = new AtomicInteger();
        registry.register(tool("write_config", a -> {
            mutations.incrementAndGet();
            JsonObject r=success(); r.addProperty("created",true); r.addProperty("path","plugins/test.yml"); return r;
        }));
        FakeModel llm=new FakeModel(cfg,List.of(text("Готово, создал конфиг."),
                reply("", "tool_calls",List.of(call("write","write_config",args("path","plugins/test.yml","content","a: 1"))),50,15),
                text("Конфиг создан. Проверку загрузки ещё не выполнял.")));
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        QueryResult result=engine.processQueryWithResult("test","Создай конфиг","user",null).get(5,TimeUnit.SECONDS);
        assertEquals(1,mutations.get());
        assertEquals(1,result.steps().size());
        assertEquals(3,llm.requests.get());
        assertTrue(result.content().startsWith("Конфиг создан"));
    }

    @Test void oversizedArgumentsRejectedBeforeAnyWriteEvenIfValidJson() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry registry=new ToolRegistry();
        AtomicInteger mutations=new AtomicInteger();
        registry.register(tool("write_config",a->{mutations.incrementAndGet();return success();}));
        FakeModel llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("big","write_config",
                args("path","plugins/large.yml","content","x".repeat(195_000)))),100,20),
                text("Нужно разделить файл на небольшие части.")));
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        QueryResult result=engine.processQueryWithResult("test","Создай большой конфиг","user",null).get(5,TimeUnit.SECONDS);
        assertEquals(0,mutations.get());
        assertTrue(result.steps().isEmpty());
        assertEquals(2,llm.requests.get());
    }

    @Test void failureAfterSuccessfulProviderResponseRetainsUsageAndTerminalEvent() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry registry=new ToolRegistry();
        registry.register(tool("read_config", a->success()));
        FakeModel llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("read","read_config",args("path","plugins/test.yml"))),100,12)));
        try (AgentDebugLogger debug=new AgentDebugLogger(temp.toFile(),cfg,LOG)) {
            AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),debug);
            QueryResult result=engine.processQueryWithResult("test","Проверь конфиг","user",null).get(5,TimeUnit.SECONDS);
            assertEquals(112,result.totalTokens());
            assertEquals(1,result.steps().size());
            List<JsonObject> events=Files.readAllLines(debug.getLogFile().toPath()).stream()
                    .map(line->JsonParser.parseString(line).getAsJsonObject()).toList();
            List<JsonObject> terminal=events.stream().filter(e->e.get("event").getAsString().equals("task.ended")).toList();
            assertEquals(1,terminal.size());
            JsonObject data=terminal.getFirst().getAsJsonObject("data");
            assertEquals("ERROR",data.get("status").getAsString());
            assertEquals(100,data.get("prompt_tokens").getAsInt());
            assertEquals(12,data.get("completion_tokens").getAsInt());
            assertEquals(2,data.get("model_calls").getAsInt());
        }
    }

    @Test void taskBudgetStopsNewMutationButKeepsIncurredTokens() throws Exception {
        AgentConfig cfg=cfg(Map.of("max_task_tokens",100));
        ToolRegistry registry=new ToolRegistry();
        AtomicInteger mutations=new AtomicInteger();
        registry.register(tool("write_config",a->{mutations.incrementAndGet();return success();}));
        FakeModel llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("a","write_config",args("content","x"))),100,10)));
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        QueryResult result=engine.processQueryWithResult("test","Создай файл","user",null).get(5,TimeUnit.SECONDS);
        assertEquals(0,mutations.get());
        assertEquals(110,result.totalTokens());
        assertEquals(1,llm.requests.get());
    }

    @Test void repeatedUnchangedReadsAreBoundedButAdviceNeedsNoTool() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry registry=new ToolRegistry();
        AtomicInteger reads=new AtomicInteger();
        registry.register(tool("grep_files",a->{reads.incrementAndGet();JsonObject r=success();r.addProperty("matches",0);return r;}));
        List<LLMResponse> many=new ArrayList<>();
        for(int i=0;i<60;i++) many.add(reply("","tool_calls",List.of(call("id"+i,"grep_files",args("path","plugins","query",i%2==0?"A":"B"))),10,1));
        FakeModel llm=new FakeModel(cfg,many);
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        QueryResult result=engine.processQueryWithResult("test","Найди причину","user",null).get(5,TimeUnit.SECONDS);
        assertTrue(reads.get()<20,"No-progress cycle was not bounded: "+reads.get());
        assertTrue(result.content().contains("повторов"));
        FakeModel advice=new FakeModel(cfg,List.of(text("Можно придумать механику путешествий. Вот три идеи.")));
        AgentEngine advisor=new AgentEngine(advice,new ToolRegistry(),cfg,LOG,temp.resolve("advice").toFile(),null);
        QueryResult creative=advisor.processQueryWithResult("test","Предложи идеи","user",null).get(5,TimeUnit.SECONDS);
        assertTrue(creative.content().startsWith("Можно придумать"));
        assertEquals(1,advice.requests.get());
    }

    @Test void invalidOptionalFieldRejectsEntireBatchBeforeFirstEdit() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        Path file = Files.createDirectories(temp.resolve("plugins")).resolve("opt.yml");
        Files.writeString(file, "a: 1\nb: 2\n");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new EditFileTool(new SecurityManager(temp.toFile(), cfg),
                new BackupManager(temp.toFile(), "backups/agent", true, LOG), null));
        JsonObject bad = args("path","plugins/opt.yml","old_text","b: 2","new_text","b: 9");
        bad.add("replace_all",new JsonObject());
        FakeModel llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(
                call("first","edit_file",args("path","plugins/opt.yml","old_text","a: 1","new_text","a: 7")),
                call("bad","edit_file",bad)),10,5),text("Пакет отклонён, правки не внесены.")));
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        QueryResult result=engine.processQueryWithResult("test","Измени обе строки","user",null).get(5,TimeUnit.SECONDS);
        assertEquals("a: 1\nb: 2\n",Files.readString(file));
        assertTrue(result.steps().isEmpty());
        assertEquals(2,llm.requests.get());
    }

    @Test void compactPreservesLatestCompleteLargeToolBatchAndGoal() {
        AgentEngine engine=new AgentEngine(null,new ToolRegistry(),cfg(Map.of()),LOG,temp.toFile(),null);
        JsonArray messages=new JsonArray();
        messages.add(args("role","system","content","system"));
        messages.add(args("role","user","content","original goal"));
        JsonObject assistant=args("role","assistant","content","");
        JsonArray calls=new JsonArray();
        for(int i=0;i<20;i++) {
            JsonObject call=args("id","call"+i,"type","function");
            call.add("function",args("name","read_config","arguments","{}"));
            calls.add(call);
        }
        assistant.add("tool_calls",calls);messages.add(assistant);
        for(int i=0;i<20;i++) messages.add(args("role","tool","tool_call_id","call"+i,"name","read_config","content","{\"success\":true}"));
        JsonArray compact=engine.smartCompact(messages,new JsonArray());
        ReActContextBudget.boundMessages(compact,new JsonArray(),180_000);
        assertEquals(20,compact.asList().stream().filter(m->"tool".equals(m.getAsJsonObject().get("role").getAsString())).count());
        assertTrue(compact.toString().contains("original goal"));
    }

    @Test void successfulAAndUnknownBDoNotBecomeCompletedTask() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry registry=new ToolRegistry();
        registry.register(tool("write_config",a->{
            JsonObject r=success();
            r.addProperty("path",a.get("path").getAsString());
            if ("plugins/b.yml".equals(a.get("path").getAsString())) {
                r.addProperty("success",false);r.addProperty("outcome_unknown",true);
            } else r.addProperty("created",true);
            return r;
        }));
        FakeModel llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(
                call("a","write_config",args("path","plugins/a.yml")),call("b","write_config",args("path","plugins/b.yml"))),10,5),
                text("Файл b.yml изменён."),text("Первый конфиг записан, состояние второго не удалось подтвердить.")));
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        QueryResult result=engine.processPlayerQuery("test","Создай два файла","user",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
        assertTrue(result.content().contains("Полное выполнение задачи не подтверждено"));
        assertTrue(result.content().contains("1 с неизвестным исходом"));
    }

    @Test void softStopDoesNotCallSummaryModelAndPreservesOnlyCompletedActions() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry registry=new ToolRegistry();
        var control=new AgentEngine.PlayerTaskControl();
        registry.register(tool("read_config",a->{control.requestSummary();return success();}));
        FakeModel llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("r","read_config",args("path","plugins/a.yml"))),80,20),
                reply("Проверил состояние, изменения ещё не вносил.","stop",List.of(),50,10)));
        AgentEngine engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        QueryResult result=engine.processPlayerQuery("test","Изучи файл","user",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
        assertEquals(100,result.totalTokens());
        assertEquals(1,llm.requests.get());
        assertEquals(1,result.steps().size());
    }

    @Test void shutdownCannotPersistOldSessionAfterClosingEngine() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        LLMClient llm=new LLMClient(cfg,LOG) {
            @Override public LLMResponse chat(JsonArray messages,JsonArray tools,String choice,AtomicBoolean signal) throws IOException {
                entered.countDown();
                try { if(!release.await(5,TimeUnit.SECONDS)) throw new IOException("test latch timeout"); }
                catch(InterruptedException ex){throw new IOException(ex);}
                return text("Обычный ответ");
            }
        };
        try(AgentDebugLogger debug=new AgentDebugLogger(temp.toFile(),cfg,LOG)) {
            AgentEngine engine=new AgentEngine(llm,new ToolRegistry(),cfg,LOG,temp.toFile(),debug);
            var future=engine.processQueryWithResult("test","Проверь","user",null);
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            engine.shutdown();
            release.countDown();
            QueryResult result=future.get(5,TimeUnit.SECONDS);
            assertEquals(15,result.totalTokens());
            assertFalse(Files.exists(temp.resolve("plugins/MattikAgent/sessions.json")));
            var terminals=Files.readAllLines(debug.getLogFile().toPath()).stream()
                    .map(line->JsonParser.parseString(line).getAsJsonObject())
                    .filter(e->"task.ended".equals(e.get("event").getAsString())).toList();
            assertEquals(1,terminals.size());
            assertEquals("ABANDONED_ON_SHUTDOWN",terminals.getFirst().getAsJsonObject("data").get("status").getAsString());
        } finally {release.countDown();}
    }

    @Test void correctedNarrativeWithoutNewEvidenceIsLimited() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        FakeModel llm = new FakeModel(cfg, List.of(text("I updated the configuration file."),
                text("I did not update it. Here is a suggestion.")));
        AgentEngine engine = new AgentEngine(llm,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("test","Update the config now","user",null,control).get(5, TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
        assertEquals(2,llm.requests.get());
    }

    @Test void copiedPreviousFailureReportCannotBeDoneWithZeroTools() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        FakeModel llm = new FakeModel(cfg, List.of(
                text("Не удалось подтвердить изменение. Не считаю задачу выполненной.\nВызовов инструментов начато: 2; результаты: 2 (success=2)."),
                text("Не удалось выполнить задачу.")));
        AgentEngine engine = new AgentEngine(llm,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("test","Удалить строку lore","user",null,control).get(5, TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
        assertEquals(2,llm.requests.get());
    }

    @Test void explicitIncompleteWithoutInventedToolsHasLimitedStatus() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        FakeModel llm = new FakeModel(cfg, List.of(text("Не удалось выполнить задачу: нет необходимых инструментов.")));
        AgentEngine engine = new AgentEngine(llm,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("test","Update the config now","user",null,control).get(5, TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
        assertEquals(1,llm.requests.get());
    }

    @Test void explicitReadCannotBeSatisfiedByAnAnswerFromOldContext() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool("read_config", a -> success()));
        FakeModel llm = new FakeModel(cfg, List.of(text("Прочитано полностью, без изменений."),
                reply("", "tool_calls", List.of(call("read", "read_config", args("path","plugins/items/crystal.yml"))), 20, 10),
                text("Прочитано полностью, без изменений.")));
        AgentEngine engine = new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        QueryResult r = engine.processPlayerQuery("test","Прочитай актуальный plugins/items/crystal.yml. Ничего не меняй.","user",null,control).get(5, TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.DONE,control.state());
        assertEquals(3,llm.requests.get());
        assertEquals(1,r.steps().size());
    }

    @Test void correctionDuringModelCallDiscardsStaleToolPlanAndPersistsActualRevision() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger mutations = new AtomicInteger();
        registry.register(tool("edit_file", a -> { mutations.incrementAndGet(); return success(); }));
        var control = new AgentEngine.PlayerTaskControl();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        List<JsonArray> seen = new ArrayList<>();
        LLMClient llm = new LLMClient(cfg, LOG) {
            @Override public LLMResponse chat(JsonArray messages, JsonArray tools, String toolChoice, AtomicBoolean signal) throws IOException {
                seen.add(messages.deepCopy());
                if (requests.getAndIncrement() == 0) {
                    entered.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timeout"); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException(ex); }
                    return reply("", "tool_calls", List.of(call("stale","edit_file",args("path","plugins/old.yml"))), 10, 5);
                }
                return text("Предлагаю новый вариант.");
            }
        };
        AgentEngine engine = new AgentEngine(llm, registry, cfg, LOG,temp.toFile(),null);
        try {
            var result=engine.processPlayerQuery("test","Предложи вариант","user",null,control);
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertTrue(control.steer("Новый вариант без изменений").contains("принято"));
            release.countDown();
            result.get(5,TimeUnit.SECONDS);
            assertEquals(0,mutations.get());
            assertEquals(2,requests.get());
            assertTrue(seen.get(1).toString().contains("Новый вариант без изменений"));
            assertTrue(Files.readString(temp.resolve("plugins/MattikAgent/sessions.json")).contains("Новый вариант без изменений"));
            assertFalse(seen.get(1).toString().contains("tool_call_id"));
            assertEquals(1,control.steeringStatus().applied());
            assertTrue(control.steeringStatus().closed());
            assertTrue(control.steer("Late").contains("закрывается"));
        } finally { release.countDown(); engine.shutdown(); }
    }

    @Test void correctionDuringBatchWaitsForAllResultsBeforeNextModelRequest() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        ToolRegistry registry = new ToolRegistry();
        var control = new AgentEngine.PlayerTaskControl();
        AtomicInteger mutations = new AtomicInteger();
        registry.register(tool("edit_file", a -> {
            if (mutations.incrementAndGet()==1) control.steer("Не выполняй больше изменений");
            return success();
        }));
        FakeModel llm = new FakeModel(cfg, List.of(reply("", "tool_calls", List.of(
                call("a","edit_file",args("path","plugins/a.yml")),
                call("b","edit_file",args("path","plugins/b.yml"))),10,5),text("Дальнейших изменений не планирую.")));
        AgentEngine engine = new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        try {
            var result=engine.processPlayerQuery("test","Проверь вариант","user",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(2,mutations.get());
            assertEquals(2,result.steps().size());
            JsonArray second=llm.seen.get(1);
            assertTrue(second.toString().contains("Не выполняй больше изменений"));
            assertTrue(second.toString().contains("tool_call_id"));
            assertEquals(1,control.steeringStatus().applied());
        } finally { engine.shutdown(); }
    }

    @Test void correctionQueueBoundedAndCancellationCannotApplyPendingInstructions() {
        var control = new AgentEngine.PlayerTaskControl();
        assertTrue(control.steer("x".repeat(2001)).contains("слишком"));
        for(int i=0;i<8;i++) assertTrue(control.steer("revision "+i).contains("принято"));
        assertTrue(control.steer("one more").contains("лимит"));
        assertFalse(control.sealIfNoCorrections());
        control.cancel();
        assertTrue(control.drainCorrections().isEmpty());
        assertEquals(8,control.seal());
        assertEquals(0,control.steeringStatus().applied());
        assertTrue(control.steeringStatus().closed());
        assertTrue(control.steer("late").contains("закрывается"));
    }
    @Test void missingArtifactValidationForcesActualCheckBeforeCompletion() throws Exception {
        var cfg = cfg(Map.of());
        var registry = new ToolRegistry();
        String path = "plugins/test.yml", version = "sha256:"+"a".repeat(64);
        registry.register(tool("write_config", input -> {var r=success();r.addProperty("path",path);r.addProperty("version",version);r.addProperty("created",true);r.addProperty("write_committed",true);return r;}));
        var validations = new AtomicInteger();
        registry.register(tool("validate_artifact", input -> {validations.incrementAndGet();var r=success();r.addProperty("path",path);r.addProperty("version",version);r.addProperty("validation_status","PASS");return r;}));
        var llm = new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("write","write_config",args("path",path,"content","a: 1"))),20,5),
            text("File created."), reply("","tool_calls",List.of(call("verify","validate_artifact",args("path",path,"expected_version",version))),20,5),text("File created. Static check passed.")));
        var engine = new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        var control = new AgentEngine.PlayerTaskControl();
        var result = engine.processPlayerQuery("validate","Create test config","user",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.DONE,control.state());
        assertEquals(1,validations.get());
        assertEquals(4,llm.requests.get());
        assertTrue(llm.seen.get(2).toString().contains("Changed artifact checks incomplete"));
        assertEquals(2,result.steps().size());
    }

    @Test void ignoredArtifactFailureCannotBecomeDone() throws Exception {
        var cfg=cfg(Map.of()); var registry=new ToolRegistry();
        String path="plugins/test.yml", version="sha256:"+"c".repeat(64);
        registry.register(tool("write_config", input->{var r=success();r.addProperty("path",path);r.addProperty("version",version);r.addProperty("write_committed",true);return r;}));
        registry.register(tool("validate_artifact", input->{var r=success();r.addProperty("path",path);r.addProperty("version",version);r.addProperty("validation_status","FAIL");return r;}));
        var llm=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("write","write_config",args("path",path,"content","bad"))),20,5),reply("","tool_calls",List.of(call("verify","validate_artifact",args("path",path))),20,5),text("File updated."),text("File updated.")));
        var engine=new AgentEngine(llm,registry,cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("invalid","Update test config","user",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
        assertEquals(4,llm.requests.get());
    }
    @Test void pausedTaskResumesFromDiskOnlyForOriginalActorAndChannel() throws Exception {
        AgentConfig cfg = cfg(Map.of());
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger writes = new AtomicInteger();
        AgentEngine.PlayerTaskControl firstControl = new AgentEngine.PlayerTaskControl();
        registry.register(tool("edit_file", a -> {
            writes.incrementAndGet();
            firstControl.requestSummary();
            JsonObject r = success(); r.addProperty("write_committed", true);
            r.addProperty("path", a.get("path").getAsString()); return r;
        }));
        FakeModel first = new FakeModel(cfg, List.of(reply("", "tool_calls", List.of(
                call("a", "edit_file", args("path", "plugins/first.yml")),
                call("b", "edit_file", args("path", "plugins/second.yml"))), 80, 20)));
        AgentEngine engine = new AgentEngine(first, registry, cfg, LOG, temp.toFile(), null);
        QueryResult paused = engine.processQueryWithResult("chan", "Patch both files", "admin", null,
                engine.captureDialogueTurn("discord:a", "001"), firstControl).get(5, TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.PAUSED, firstControl.state());
        assertEquals("soft_stop", firstControl.terminalReason());
        assertEquals(1, writes.get(), "a soft stop must not dispatch the next mutation");
        assertEquals(100, paused.totalTokens());
        assertEquals(2, paused.steps().size(), "skipped call gets an explicit not-executed receipt");
        assertFalse(paused.steps().get(1).success());
        String id = firstControl.taskId();
        engine.shutdown();

        ToolRegistry nextRegistry = new ToolRegistry();
        nextRegistry.register(tool("edit_file", a -> {
            writes.incrementAndGet();
            JsonObject r=success(); r.addProperty("write_committed", true);
            r.addProperty("path", a.get("path").getAsString()); return r;
        }));
        FakeModel second = new FakeModel(cfg, List.of(reply("", "tool_calls",
                List.of(call("c", "edit_file", args("path", "plugins/second.yml"))), 50, 5),
                text("Both files updated.")));
        AgentEngine resumed = new AgentEngine(second, nextRegistry, cfg, LOG, temp.toFile(), null);
        assertEquals(id, resumed.latestPausedTaskId("chan", "discord:a").orElseThrow());
        assertTrue(resumed.latestPausedTaskId("chan", "discord:b").isEmpty());
        assertTrue(resumed.latestPausedTaskId("other", "discord:a").isEmpty());
        var denied = new AgentEngine.PlayerTaskControl();
        resumed.resumeQueryWithResult("chan", id, "other admin", null,
                resumed.captureDialogueTurn("discord:b", "002"), denied).get(5, TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.ERROR, denied.state());
        assertEquals(0, second.requests.get());
        var next = new AgentEngine.PlayerTaskControl();
        QueryResult result = resumed.processQueryWithResult("chan", "continue", "admin", null,
                resumed.captureDialogueTurn("discord:a", "003"), next).get(5, TimeUnit.SECONDS);
        assertEquals(id, next.taskId());
        assertEquals(AgentEngine.PlayerTaskState.DONE, next.state());
        assertEquals(2, writes.get(), "must not replay the committed first edit");
        assertEquals(70, result.totalTokens(), "resumed usage is only the new slice for quota");
        assertTrue(second.seen.getFirst().toString().contains("Patch both files"));
        assertTrue(second.seen.getFirst().toString().contains("plugins/first.yml"));
        assertTrue(resumed.latestPausedTaskId("chan", "discord:a").isEmpty());
        resumed.shutdown();
    }

    @Test void finiteModelBudgetParksRatherThanDiscardsTask() throws Exception {
        AgentConfig cfg=cfg(Map.of("max_model_calls",1));
        ToolRegistry registry=new ToolRegistry();
        registry.register(tool("read_config",a->success()));
        FakeModel first=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("r","read_config",args("path","plugins/sample.yml"))),10,5)));
        AgentEngine engine=new AgentEngine(first,registry,cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("test","Read the sample", "admin",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
        assertEquals("budget_model_calls",control.terminalReason());
        assertTrue(engine.latestPausedTaskId("test","test").isPresent());
        engine.shutdown();
    }

    @Test void interruptedBatchCheckpointCannotBeResumedOrDispatched() throws Exception {
        var store=new TaskCheckpointStore(temp);
        String id=java.util.UUID.randomUUID().toString();
        JsonObject user=new JsonObject();user.addProperty("role","user");user.addProperty("content","mutate once");
        JsonArray messages=new JsonArray();messages.add(user);
        var turn=new DialogueTurn(java.time.Instant.now(),"discord:a","1");
        store.save(TaskCheckpointStore.Checkpoint.create(id,"channel",turn,"mutate once",user,user,messages,
                List.of(),List.of(),List.of(),true));
        AgentConfig cfg=cfg(Map.of());
        FakeModel model=new FakeModel(cfg,List.of(text("Should not run")));
        AgentEngine engine=new AgentEngine(model,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        engine.resumeQueryWithResult("channel",id,"admin",null,turn,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.ERROR,control.state());
        assertEquals("checkpoint_unavailable",control.terminalReason());
        assertEquals(0,model.requests.get());
        assertTrue(engine.latestPausedTaskId("channel","discord:a").isEmpty());
        assertTrue(store.load(id).orElseThrow().inFlight());
        engine.shutdown();
    }

    @Test void gameplayReceiptWaitsForInGameTestAndAcceptsFeedbackOnResume() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry tools=new ToolRegistry();
        String path="plugins/ExecutableItems/items/test.yml",version="sha256:"+"a".repeat(64);
        tools.register(tool("edit_file",a->{JsonObject r=success();r.addProperty("path",path);r.addProperty("version",version);r.addProperty("write_committed",true);return r;}));
        tools.register(tool("validate_artifact",a->{JsonObject r=success();r.addProperty("path",path);r.addProperty("version",version);r.addProperty("validation_status","PASS");return r;}));
        tools.register(tool("execute_command",a->{JsonObject r=success();r.addProperty("command","ei reload");r.addProperty("reload_verified",true);r.addProperty("reload_receipt","plugin report");r.addProperty("verification_status","EXECUTABLEITEMS_RELOAD_REPORTED");return r;}));
        FakeModel first=new FakeModel(cfg,List.of(
                reply("","tool_calls",List.of(call("w","edit_file",args("path",path))),10,5),
                reply("","tool_calls",List.of(call("v","validate_artifact",args("path",path))),10,5),
                reply("","tool_calls",List.of(call("r","execute_command",args("command","ei reload"))),10,5),
                text("Use the item in the test world and expect a glow.")));
        AgentEngine engine=new AgentEngine(first,tools,cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        QueryResult result=engine.processPlayerQuery("owner","Make an item glow", "admin",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.WAITING_VERIFICATION,control.state());
        assertEquals("gameplay_verification_pending",control.terminalReason());
        assertTrue(result.content().contains("expect a glow"));
        String id=control.taskId();
        engine.shutdown();

        FakeModel next=new FakeModel(cfg,List.of(text("Observed feedback; I have not made new changes.")));
        AgentEngine resumed=new AgentEngine(next,tools,cfg,LOG,temp.toFile(),null);
        var feedback=new AgentEngine.PlayerTaskControl();
        resumed.resumeQueryWithResult("owner",id,"admin",null,resumed.captureDialogueTurn("owner","new"),feedback,
                "The test item did not glow.").get(5,TimeUnit.SECONDS);
        assertTrue(next.seen.getFirst().toString().contains("The test item did not glow"));
        assertTrue(resumed.latestPausedTaskId("owner","owner").isPresent());
        resumed.shutdown();
    }

    @Test void economyDiscoversOptionalSchemaAndRestoresItAfterPause() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry tools=new ToolRegistry();
        var control=new AgentEngine.PlayerTaskControl();
        tools.register(tool("web_fetch", a->{control.requestSummary();return success();}));
        JsonObject discover=new JsonObject();JsonArray names=new JsonArray();names.add("web_fetch");discover.add("names",names);
        FakeModel first=new FakeModel(cfg,List.of(
                reply("","tool_calls",List.of(call("d","discover_tools",discover)),10,5),
                reply("","tool_calls",List.of(call("w","web_fetch",args("url","https://example.com"))),10,5)));
        try(AgentDebugLogger debug=new AgentDebugLogger(temp.toFile(),cfg,LOG)) {
            AgentEngine engine=new AgentEngine(first,tools,cfg,LOG,temp.toFile(),debug);
            engine.processPlayerQuery("owner","Find documentation","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
            assertFalse(schemaHas(first.seenTools.getFirst(),"web_fetch"));
            assertTrue(schemaHas(first.seenTools.getFirst(),"discover_tools"));
            assertTrue(schemaHas(first.seenTools.get(1),"web_fetch"));
            String logs=Files.readString(debug.getLogFile().toPath());
            assertTrue(logs.contains("context.initial_budget"));
            assertTrue(logs.contains("tool_schema_json_chars"));
            engine.shutdown();
        }
        FakeModel next=new FakeModel(cfg,List.of(text("Documentation obtained.")));
        AgentEngine resumed=new AgentEngine(next,tools,cfg,LOG,temp.toFile(),null);
        var resumedControl=new AgentEngine.PlayerTaskControl();
        resumed.processPlayerQuery("owner","continue","admin",null,resumedControl).get(5,TimeUnit.SECONDS);
        assertTrue(schemaHas(next.seenTools.getFirst(),"web_fetch"));
        resumed.shutdown();
    }

    private static boolean schemaHas(JsonArray schemas,String name) {
        return schemas.asList().stream().anyMatch(x->name.equals(x.getAsJsonObject().getAsJsonObject("function").get("name").getAsString()));
    }

    @Test void repeatedLogReadParksBeforeBudgetAndRequiresActualReplan() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry tools=new ToolRegistry();AtomicInteger reads=new AtomicInteger();
        tools.register(tool("get_server_logs",a->{reads.incrementAndGet();JsonObject r=success();r.addProperty("logs","same repeated error");return r;}));
        List<LLMResponse> sequence=new ArrayList<>();
        for(int i=0;i<30;i++)sequence.add(reply("","tool_calls",List.of(call("t"+i,"get_server_logs",args("query","getAmount"))),10,5));
        FakeModel first=new FakeModel(cfg,sequence);
        AgentEngine engine=new AgentEngine(first,tools,cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("owner","Fix console spam","admin",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
        assertEquals("loop_no_progress",control.terminalReason());
        assertTrue(reads.get()<10);
        int previous=first.requests.get();
        var same=new AgentEngine.PlayerTaskControl();
        engine.processPlayerQuery("owner","continue","admin",null,same).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.PAUSED,same.state());
        assertEquals(previous,first.requests.get(),"plain continue does not clear a hard no-progress latch");
        engine.shutdown();
    }

    @Test void ownerQuotaRemainsIndependentOfUnlimitedTaskBudget() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        FakeModel model=new FakeModel(cfg,List.of(text("Should not run")));
        AgentEngine engine=new AgentEngine(model,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        control.setTokenAllowance(1);
        engine.processPlayerQuery("owner","Analyze the project","admin",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
        assertEquals("quota_budget",control.terminalReason());
        assertEquals(0,model.requests.get());
        assertTrue(engine.latestPausedTaskId("owner","owner").isPresent());
        engine.shutdown();
    }

    @Test void storageCapPreservesInFlightMarkerInsteadOfReplayingMutation() throws Exception {
        AgentConfig cfg=cfg(Map.of());
        ToolRegistry tools=new ToolRegistry();
        AtomicInteger mutations=new AtomicInteger();
        tools.register(tool("edit_file",a->{mutations.incrementAndGet();var r=success();r.addProperty("content","x".repeat(8000));return r;}));
        FakeModel model=new FakeModel(cfg,List.of(reply("","tool_calls",List.of(call("w","edit_file",args("path","plugins/storage.yml","new_text","x".repeat(30_000)))),10,5)));
        var store=new TaskCheckpointStore(temp,40_000);
        AgentEngine engine=new AgentEngine(model,tools,cfg,LOG,temp.toFile(),null,java.time.Clock.systemUTC(),store);
        var control=new AgentEngine.PlayerTaskControl();
        try {
            engine.processPlayerQuery("owner","Change artifact", "admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(1,mutations.get());
            assertEquals("checkpoint_storage",control.terminalReason());
            assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
            assertTrue(store.load(control.taskId()).orElseThrow().inFlight());
            assertTrue(engine.latestPausedTaskId("owner","owner").isEmpty());
            assertEquals(1,model.requests.get());
        } finally { engine.shutdown(); }
    }

    @Test void checkpointSaveOverCapLeavesPreviousSafeRecord() throws Exception {
        var store=new TaskCheckpointStore(temp,2_000);
        String id=java.util.UUID.randomUUID().toString();
        var user=args("role","user","content","goal");
        var turn=new DialogueTurn(java.time.Instant.now(),"owner","1");
        JsonArray initial=new JsonArray();initial.add(user);
        var previous=TaskCheckpointStore.Checkpoint.create(id,"channel",turn,"goal",user,user,initial,List.of(),List.of(),List.of(),false);
        store.save(previous);
        JsonArray oversized=new JsonArray();oversized.add(args("role","user","content","x".repeat(3000)));
        assertThrows(IOException.class,()->store.save(TaskCheckpointStore.Checkpoint.create(id,"channel",turn,"goal",user,user,oversized,List.of(),List.of(),List.of(),false)));
        assertEquals(previous.messages(),store.load(id).orElseThrow().messages());
        assertFalse(store.load(id).orElseThrow().inFlight());
    }
    @Test void truncatedVersionedReadsRemainProgressAcrossCheckpointReplay() throws Exception {
        AgentConfig cfg=cfg(Map.of("max_model_calls",5));
        ToolRegistry tools=new ToolRegistry();
        AtomicInteger reads=new AtomicInteger();
        tools.register(tool("read_config",a->{var r=success();r.addProperty("path","plugins/live.yml");
            r.addProperty("version","v"+reads.incrementAndGet());
            r.addProperty("content","x".repeat(12_000));return r;}));
        List<LLMResponse> sequence=new ArrayList<>();
        for(int i=0;i<5;i++)sequence.add(reply("","tool_calls",List.of(call("r"+i,"read_config",args("path","plugins/live.yml"))),10,5));
        FakeModel first=new FakeModel(cfg,sequence);
        AgentEngine engine=new AgentEngine(first,tools,cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        try {
            engine.processPlayerQuery("owner","Read live config", "admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(5,reads.get()); assertEquals("budget_model_calls",control.terminalReason());
        } finally { engine.shutdown(); }
        FakeModel next=new FakeModel(cfg,List.of(text("Read complete.")));
        AgentEngine resumed=new AgentEngine(next,tools,cfg,LOG,temp.toFile(),null);
        try {
            var nextControl=new AgentEngine.PlayerTaskControl();
            resumed.resumeQueryWithResult("owner",control.taskId(),"admin",null,resumed.captureDialogueTurn("owner","resume"),nextControl).get(5,TimeUnit.SECONDS);
            assertEquals(1,next.requests.get());
            assertNotEquals("loop_no_progress",nextControl.terminalReason());
        } finally { resumed.shutdown(); }
    }
}
