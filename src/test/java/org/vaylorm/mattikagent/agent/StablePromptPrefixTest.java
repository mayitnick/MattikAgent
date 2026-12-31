package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class StablePromptPrefixTest {
    private static final String BOUNDARY="\n\n=== DYNAMIC SERVER CONTEXT ===\n";
    private static final Logger LOG=Logger.getAnonymousLogger();
    @TempDir Path root;
    static String system(JsonArray messages){return messages.get(0).getAsJsonObject().get("content").getAsString();}
    static String prefix(String system){
        int i=system.lastIndexOf(BOUNDARY);assertTrue(i>0);return system.substring(0,i);
    }
    static AgentConfig cfg(){
        return AgentConfig.fromMap(Map.of("llm",Map.of("step_delay_ms",0),"agent",Map.of("mode","economy")));
    }
    static LLMResponse text(String answer){
        return new LLMResponse(answer,List.of(),new JsonObject(),12,4,16,0,false,"stop");
    }
    @Test void identicalPolicyBytesAcrossDifferentAuthorsTasksClearAndChangedMapOrSkillCatalogue()throws Exception{
        List<JsonArray> requests=new ArrayList<>();AgentConfig cfg=cfg();
        LLMClient model=new LLMClient(cfg,LOG){
            @Override public LLMResponse chat(JsonArray messages,JsonArray tools,String choice,AtomicBoolean signal)throws IOException{
                requests.add(messages.deepCopy());return text("Информация получена.");
            }
        };
        var engine=new AgentEngine(model,new ToolRegistry(),cfg,LOG,root.toFile(),null);
        try{
            AtomicReference<String> map=new AtomicReference<>("Verified gameplay dirs: plugins/Skript/scripts [detected]");
            engine.setServerGrounding(map::get);
            Path instructions=root.resolve("plugins/MattikAgent/instructions.md");
            Files.writeString(instructions,"OWNER_STABLE_POLICY",StandardCharsets.UTF_8);
            engine.processQueryWithResult("session-A","First distinct question","AliceTestUser",null).get(5,TimeUnit.SECONDS);
            engine.clearSession("session-A");
            map.set("Verified gameplay dirs: plugins/ExecutableItems/items [detected]");
            assertTrue(engine.getSkillManager().saveSkill("cache-demo","Dynamic skill description","Example content"));
            engine.processQueryWithResult("session-B","Second distinct question","BobTestUser",null).get(5,TimeUnit.SECONDS);
            assertEquals(2,requests.size());
            String a=system(requests.get(0)),b=system(requests.get(1));
            assertArrayEquals(prefix(a).getBytes(StandardCharsets.UTF_8),prefix(b).getBytes(StandardCharsets.UTF_8));
            assertTrue(prefix(a).contains("OWNER_STABLE_POLICY"));
            assertTrue(prefix(a).contains("save_skill")); // policy present even with empty catalogue
            for(String forbidden:List.of("AliceTestUser","BobTestUser","session-A","session-B","First distinct question","Second distinct question","plugins/Skript/scripts","cache-demo"))
                assertFalse(prefix(a).contains(forbidden),forbidden);
            assertTrue(a.contains("plugins/Skript/scripts"));assertTrue(b.contains("plugins/ExecutableItems/items"));
            assertTrue(b.contains("cache-demo"));assertNotEquals(a,b);
            assertTrue(requests.get(0).toString().contains("First distinct question"));
            assertTrue(requests.get(1).toString().contains("Second distinct question"));
        }finally{engine.shutdown();}
    }
    @Test void softPauseResumeRefreshesDynamicBlockWithoutChangingPrefixOrOriginalMission()throws Exception{
        AgentConfig cfg=cfg();List<JsonArray> requests=new ArrayList<>();AtomicInteger calls=new AtomicInteger();
        var control=new AgentEngine.PlayerTaskControl();ToolRegistry registry=new ToolRegistry();
        registry.register(new AgentTool(){
            public String getName(){return "read_config";}
            public String getDescription(){return "Synthetic read";}
            public JsonObject getParametersSchema(){JsonObject s=new JsonObject();s.addProperty("type","object");return s;}
            public JsonObject execute(JsonObject args){
                control.requestSummary();JsonObject out=new JsonObject();out.addProperty("success",true);out.addProperty("content","fixture");
                return out;
            }
        });
        LLMClient model=new LLMClient(cfg,LOG){
            @Override public LLMResponse chat(JsonArray messages,JsonArray tools,String choice,AtomicBoolean signal)throws IOException{
                requests.add(messages.deepCopy());
                if(calls.getAndIncrement()==0)return new LLMResponse("",List.of(new LLMResponse.ToolCall("read","read_config","{\"path\":\"plugins/fixture.yml\"}")),new JsonObject(),12,4,16,0,false,"tool_calls");
                return text("Сохранённая задача продолжена.");
            }
        };
        var engine=new AgentEngine(model,registry,cfg,LOG,root.toFile(),null);
        try{
            AtomicReference<String> map=new AtomicReference<>("verified-map-v1");
            engine.setServerGrounding(map::get);
            engine.processPlayerQuery("owner","Original task mission retained","Owner",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
            map.set("verified-map-v2");
            var resumed=new AgentEngine.PlayerTaskControl();
            engine.resumeQueryWithResult("owner",control.taskId(),"Owner",null,engine.captureDialogueTurn("owner",""),resumed).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.DONE,resumed.state());
            assertEquals(control.taskId(),resumed.taskId());
            String a=system(requests.get(0)),b=system(requests.get(1));
            assertEquals(prefix(a),prefix(b));assertTrue(a.contains("verified-map-v1"));assertTrue(b.contains("verified-map-v2"));
            assertFalse(b.contains("verified-map-v1"));
            assertTrue(requests.get(1).toString().contains("Original task mission retained"));
            assertEquals(1,b.split("=== DYNAMIC SERVER CONTEXT ===",-1).length-1);
        }finally{engine.shutdown();}
    }
    @Test void diagnosticsSeparateDynamicDataFromStablePolicyAndDoNotDuplicateCharCounts(){
        String system="Stable policy\n=== owner (plugins/MattikAgent/instructions.md) ===\nOWNER"+BOUNDARY+"MAP\n<available_skills>DATA</available_skills>";
        JsonObject d=PromptBudgetDiagnostics.measure(system,List.of(),"","","",new JsonArray());
        assertEquals(system.length(),d.get("system_policy_chars").getAsInt()+d.get("operator_instructions_chars").getAsInt()
                +d.get("skill_index_chars").getAsInt()+d.get("server_context_chars").getAsInt());
        assertEquals(system.lastIndexOf(BOUNDARY),d.get("stable_prefix_chars").getAsInt());
        assertFalse(d.toString().contains("OWNER"));assertFalse(d.toString().contains("MAP"));assertFalse(d.toString().contains("DATA"));
    }
}
