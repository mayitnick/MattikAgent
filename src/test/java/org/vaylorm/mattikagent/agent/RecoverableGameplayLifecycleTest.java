package org.vaylorm.mattikagent.agent;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.*;
import org.vaylorm.mattikagent.tools.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import java.util.function.Function;
import java.nio.file.Path;
import java.io.IOException;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class RecoverableGameplayLifecycleTest {
    @TempDir Path temp;
    static final Logger LOG=Logger.getAnonymousLogger();
    static final String PATH="plugins/Skript/scripts/report.sk";
    static final String VERSION="sha256:"+"a".repeat(64);
    static JsonObject obj(Object... fields) {
        JsonObject o=new JsonObject();
        for(int i=0;i<fields.length;i+=2){String key=(String)fields[i];Object v=fields[i+1];if(v instanceof Boolean b)o.addProperty(key,b);else o.addProperty(key,v.toString());}
        return o;
    }
    static AgentTool tool(String name,Function<JsonObject,JsonObject> action) {
        return new AgentTool(){
            public String getName(){return name;}
            public String getDescription(){return "synthetic";}
            public JsonObject getParametersSchema(){return obj("type","object");}
            public JsonObject execute(JsonObject input){return action.apply(input);}
        };
    }
    static LLMResponse response(String content,String reason,LLMResponse.ToolCall... calls) {
        return new LLMResponse(content,List.of(calls),obj("role","assistant","content",content),10,5,15,0,false,reason);
    }
    static LLMResponse invoke(String id,String name,JsonObject args){return response("","tool_calls",new LLMResponse.ToolCall(id,name,args.toString()));}
    static class FakeModel extends LLMClient {
        final List<LLMResponse> sequence;
        final AtomicInteger requests=new AtomicInteger();
        final List<JsonArray> seen=new ArrayList<>();
        FakeModel(AgentConfig cfg,List<LLMResponse> sequence){super(cfg,LOG);this.sequence=sequence;}
        @Override public LLMResponse chat(JsonArray messages,JsonArray tools,String choice,AtomicBoolean signal)throws IOException {
            seen.add(messages.deepCopy());int i=requests.getAndIncrement();
            if(i>=sequence.size())throw new IOException("Synthetic fixture exhausted");
            return sequence.get(i);
        }
    }
    static class Fixture {
        final AgentConfig cfg=AgentConfig.fromMap(Map.of("llm",Map.of("auto_model_limits",false,"step_delay_ms",0),"agent",Map.of("mode","economy"),"security",Map.of("allowed_directories",List.of("plugins"))));
        final ToolRegistry registry=new ToolRegistry();
        final AtomicInteger all=new AtomicInteger(),named=new AtomicInteger(),writes=new AtomicInteger();
        final FakeModel model;
        Fixture(){
            registry.register(tool("write_config",a->{writes.incrementAndGet();return obj("success",true,"path",PATH,"version",VERSION,"created",true,"write_committed",true);}));
            registry.register(tool("validate_artifact",a->obj("success",true,"path",PATH,"version",VERSION,"validation_status","UNSUPPORTED","runtime_status","UNVERIFIED")));
            registry.register(tool("execute_command",a->{
                String c=a.get("command").getAsString();
                if(c.equals("sk reload all")){all.incrementAndGet();return obj("success",true,"command",c,"command_status","DISPATCHED_UNVERIFIED","verification_status","UNVERIFIED","verified",false);}
                if(c.equals("sk reload report")){named.incrementAndGet();return obj("success",true,"command",c,"command_status","DISPATCHED_UNVERIFIED","verification_status","NAMED_SKRIPT_RELOAD_REPORTED","reload_receipt","Successfully reloaded report.sk. (81ms)","reload_verified",true,"verified",false);}
                throw new AssertionError("Unexpected synthetic command");
            }));
            model=new FakeModel(cfg,List.of(invoke("w","write_config",obj("path",PATH,"content","command /report:")),
                    invoke("v","validate_artifact",obj("path",PATH,"expected_version",VERSION)),
                    invoke("r","execute_command",obj("command","sk reload all")),
                    response("Try /report in the test world and expect a message.","stop"),
                    invoke("named","execute_command",obj("command","sk reload report")),
                    response("Try /report in the test world and expect a message.","stop")));
        }
    }
    @Test void recoverableMissingNamedReloadMustOfferModelNextStepBeforePause() throws Exception {
        Fixture f=new Fixture();AgentEngine engine=new AgentEngine(f.model,f.registry,f.cfg,LOG,temp.toFile(),null);
        try {
            var control=new AgentEngine.PlayerTaskControl();
            var result=engine.processPlayerQuery("owner","Create report.sk and load it without reloading the server so /report can be tested","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(1,f.writes.get(),"one write");assertEquals(1,f.all.get(),"initial unverified all reload");
            assertEquals(6,f.model.requests.get(),"model should get opportunity to use available named reload; actual state="+control.state()+" reason="+control.terminalReason()+" steps="+result.steps().size());
            assertEquals(1,f.named.get(),"must be named rather than repeat all reload");
            assertEquals(AgentEngine.PlayerTaskState.WAITING_VERIFICATION,control.state());
        } finally {engine.shutdown();}
    }
    @Test void actualPauseCauseMustSurviveCheckpointAndExactAckNeedsNoModel() throws Exception {
        Fixture f=new Fixture();
        // Keep missing typed report genuinely unresolved; bounded recovery gets honest text, not fake evidence.
        var model=new FakeModel(f.cfg,List.of(invoke("w","write_config",obj("path",PATH,"content","command /report:")),
                invoke("v","validate_artifact",obj("path",PATH,"expected_version",VERSION)),
                invoke("r","execute_command",obj("command","sk reload all")),
                response("The command may be ready for testing; load not confirmed.","stop"),
                response("A scoped runtime report is unavailable.","stop"),
                response("A scoped runtime report is unavailable.","stop")));
        AgentEngine engine=new AgentEngine(model,f.registry,f.cfg,LOG,temp.toFile(),null);
        var control=new AgentEngine.PlayerTaskControl();
        try {
            engine.processPlayerQuery("owner","Create report.sk and load it so /report can be tested","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
            assertEquals("gameplay_load_unconfirmed",control.terminalReason());
            var stored=new TaskCheckpointStore(temp).load(control.taskId()).orElseThrow();
            assertEquals(control.terminalReason(),stored.pauseReason());
            assertNull(stored.stopReason(),"guard latch and actual pause cause are separate");
            assertTrue(control.resumable());
        } finally {engine.shutdown();}
        var next=new FakeModel(f.cfg,List.of());
        AgentEngine resumed=new AgentEngine(next,f.registry,f.cfg,LOG,temp.toFile(),null);
        try {
            var ack=new AgentEngine.PlayerTaskControl();
            resumed.resumeQueryWithResult("owner",control.taskId(),"admin",null,resumed.captureDialogueTurn("owner","checked"),ack,
                    "verified: works").get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.DONE,ack.state());
            assertEquals("gameplay_admin_confirmed",ack.terminalReason());
            assertEquals(0,next.requests.get());
            assertEquals(1,f.writes.get());
            assertEquals(0,f.named.get());
            assertFalse(ack.resumable());
        } finally {resumed.shutdown();}
    }

    @Test void recoverableRejectedBatchesKeepSafeCheckpointAndCause() throws Exception {
        var cfg=AgentConfig.fromMap(Map.of("llm",Map.of("auto_model_limits",false,"step_delay_ms",0),"agent",Map.of("mode","economy")));
        var registry=new ToolRegistry(); AtomicInteger writes=new AtomicInteger();
        registry.register(tool("write_config",a->{writes.incrementAndGet();return obj("success",true,"path","plugins/test.properties","version",VERSION,"created",true,"write_committed",true);}));
        var model=new FakeModel(cfg,List.of(invoke("ok","write_config",obj("path","plugins/test.properties","content","x=1")),
                invoke("bad1","missing_tool",obj("x","y")),invoke("bad2","missing_tool",obj("x","y")),invoke("bad3","missing_tool",obj("x","y"))));
        var engine=new AgentEngine(model,registry,cfg,LOG,temp.toFile(),null);
        try {
            var control=new AgentEngine.PlayerTaskControl();
            engine.processPlayerQuery("owner","Write sample configuration, then complete next safe operation.","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(1,writes.get());
            assertEquals(AgentEngine.PlayerTaskState.LIMITED,control.state());
            assertTrue(control.resumable());
            var checkpoint=new TaskCheckpointStore(temp).load(control.taskId()).orElseThrow();
            assertFalse(checkpoint.inFlight());
            assertEquals(control.terminalReason(),checkpoint.pauseReason());
            assertEquals(0,engine.getHistorySize("owner"),"resumable limit must not duplicate completed history");
        } finally {engine.shutdown();}
    }

    @Test void directImplementationCannotFinishAsAdviceButConsultationCan() throws Exception {
        var cfg=AgentConfig.fromMap(Map.of("llm",Map.of("auto_model_limits",false,"step_delay_ms",0),"agent",Map.of("mode","economy")));
        var model=new FakeModel(cfg,List.of(response("Here is a possible approach. Add a script yourself.","stop"),
                response("Here is a possible approach. Add a script yourself.","stop")));
        var engine=new AgentEngine(model,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        try {
            var control=new AgentEngine.PlayerTaskControl();
            engine.processPlayerQuery("owner","Implement /report on the server now. Create the required script.","admin",null,control).get(5,TimeUnit.SECONDS);
            assertNotEquals(AgentEngine.PlayerTaskState.DONE,control.state());
            assertTrue(control.resumable());
        } finally {engine.shutdown();}
        var advice=new FakeModel(cfg,List.of(response("Here is a possible approach. Add a script yourself.","stop")));
        var other=new AgentEngine(advice,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        try {
            var control=new AgentEngine.PlayerTaskControl();
            other.processPlayerQuery("other","Suggest an example of a /report command without modifying this server.","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.DONE,control.state());
        } finally {other.shutdown();}
    }

    @Test void usefulLengthFragmentsDoNotConsumeEmptyTurnRecoveryBudget() throws Exception {
        var cfg=AgentConfig.fromMap(Map.of("llm",Map.of("auto_model_limits",false,"step_delay_ms",0),"agent",Map.of("mode","economy")));
        var model=new FakeModel(cfg,List.of(response("A. ","length"),response("B. ","length"),
                response("C. ","length"),response("D. ","length"),response("E.","stop")));
        var engine=new AgentEngine(model,new ToolRegistry(),cfg,LOG,temp.toFile(),null);
        try {
            var control=new AgentEngine.PlayerTaskControl();
            var result=engine.processPlayerQuery("owner","Suggest ideas only.","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.DONE,control.state());
            assertEquals("A. B. C. D. E.",result.content());
        } finally {engine.shutdown();}
    }
}
