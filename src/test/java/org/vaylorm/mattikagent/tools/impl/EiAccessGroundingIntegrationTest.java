package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.PluginGrounding;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class EiAccessGroundingIntegrationTest {
    @TempDir Path temp;
    private static final Logger LOG=Logger.getAnonymousLogger();
    private static JsonObject args(String... fields){
        JsonObject o=new JsonObject();for(int i=0;i<fields.length;i+=2)o.addProperty(fields[i],fields[i+1]);return o;
    }
    @Test void exactPermissionInspectorDistinguishesDefaultFromActualAndOffline(){
        AtomicInteger lookups=new AtomicInteger();
        var tool=new InspectEiAccessTool((node,player)->{
            lookups.incrementAndGet();assertEquals("ei.item.pocket_firefly",node);
            boolean online=player.equals("Tester");
            return new InspectEiAccessTool.Observation(PluginGrounding.State.ENABLED,PluginGrounding.State.ABSENT,
                    "TRUE",true,online,online?false:null,online?false:null);
        });
        var denied=tool.execute(args("item_id","pocket_firefly","player","Tester"));
        assertTrue(denied.get("registered_default_non_op").getAsBoolean());assertFalse(denied.get("has_permission").getAsBoolean());
        assertFalse(denied.get("player_is_op").getAsBoolean());assertEquals("ABSENT",denied.get("luckperms").getAsString());
        var offline=tool.execute(args("item_id","pocket_firefly","player","OfflineTester"));
        assertFalse(offline.get("online").getAsBoolean());assertFalse(offline.has("has_permission"));assertEquals("UNKNOWN_OFFLINE_OR_NOT_FOUND",offline.get("player_permission_status").getAsString());
        assertFalse(tool.execute(args("item_id","*","player","Tester")).get("success").getAsBoolean());
        assertFalse(tool.execute(args("item_id","pocket_firefly","player","*")).get("success").getAsBoolean());
        assertEquals(2,lookups.get());
    }
    @Test void missingPluginCommandNotDispatchedEvenInScheduledWrapper() throws Exception{
        AtomicInteger actualDispatch=new AtomicInteger();
        var callback=new ExecuteCommandTool.QueuedDispatch<Boolean>(()->
                ExecuteCommandTool.dispatchWithPluginPreflight("/luckperms:lp group default info",
                        name->PluginGrounding.State.ABSENT,()->{actualDispatch.incrementAndGet();return true;}));
        callback.run();
        ExecuteCommandTool.DispatchFailure no=assertThrows(ExecuteCommandTool.DispatchFailure.class,
                ()->callback.await(1,TimeUnit.SECONDS));
        JsonObject result=ExecuteCommandTool.failedResult("lp group default info",no);
        assertEquals("NOT_EXECUTED",result.get("command_status").getAsString());
        assertEquals("PLUGIN_NOT_INSTALLED",result.get("error_code").getAsString());
        assertEquals("inspect_ei_access",result.get("recommended_tool").getAsString());
        assertEquals(0,actualDispatch.get());assertFalse(result.get("outcome_unknown").getAsBoolean());
        assertTrue(ExecuteCommandTool.dispatchWithPluginPreflight("ei reload",p->PluginGrounding.State.ENABLED,()->{actualDispatch.incrementAndGet();return true;}));
        assertEquals(1,actualDispatch.get());
    }
    private static LLMResponse call(String id,String name,JsonObject args){
        return new LLMResponse("",List.of(new LLMResponse.ToolCall(id,name,args.toString())),new JsonObject(),50,10,60,0,false,"tool_calls");
    }
    private static LLMResponse finalText(){
        return new LLMResponse("Обычный игрок Tester может использовать предмет по текущему разрешению. Для проверки: нажмите ПКМ, ожидается ночное зрение 10 секунд.",List.of(),new JsonObject(),50,10,60,0,false,"stop");
    }
    @Test void revisionWithAbsentLuckPermsPerformsExactChangeBeforeAccessCheckThenWaitsForGameplay()throws Exception{
        String path="plugins/ExecutableItems/items/Misc/pocket_firefly.yml";
        Path file=temp.resolve(path);Files.createDirectories(file.getParent());
        String original="name: Pocket Firefly\nmaterial: AMETHYST_SHARD\nusage: -1\nlore:\n- Night vision 12 seconds\nactivators:\n  a:\n    option: PLAYER_RIGHT_CLICK\n    cooldownFeatures:\n      cooldown: 15\n    usageModification: 0\n    playerCommands:\n    - minecraft:effect give %player% minecraft:night_vision 12 0 true\n";
        String changed=original.replace("12 seconds","10 seconds").replace("night_vision 12","night_vision 10");
        Files.writeString(file,original);
        AgentConfig cfg=AgentConfig.fromMap(Map.of("llm",Map.of("step_delay_ms",0),"agent",Map.of("mode","economy"),
                "security",Map.of("allowed_directories",List.of("plugins"))));
        ToolRegistry tools=new ToolRegistry();SecurityManager sec=new SecurityManager(temp.toFile(),cfg);
        tools.register(new ReadConfigTool(sec));tools.register(new EditFileTool(sec,new BackupManager(temp.toFile(),"backups/agent",true,LOG)));
        tools.register(new ValidateArtifactTool(sec));
        List<String> observedEffects=new ArrayList<>();
        tools.register(new AgentTool(){
            public String getName(){return "execute_command";}
            public String getDescription(){return "Synthetic actual command receipt";}
            public JsonObject getParametersSchema(){return new ExecuteCommandTool((org.bukkit.plugin.Plugin)null).getParametersSchema();}
            public JsonObject execute(JsonObject a)throws Exception{
                String cmd=a.get("command").getAsString();
                try{return ExecuteCommandTool.dispatchWithPluginPreflight(cmd,
                        plugin->plugin.equals("ExecutableItems")?PluginGrounding.State.ENABLED:PluginGrounding.State.ABSENT,()->{
                            observedEffects.add(cmd);
                            assertEquals(changed,Files.readString(file));
                            String tail="[12:00:00] [Server thread/INFO]: ExecutableItems Reloading...\n"
                                    +"[12:00:01] [Server thread/INFO]: ExecutableItems Amount of Executable Items configurations loaded: 1\n"
                                    +"[12:00:01] [Server thread/INFO]: ExecutableItems Successfully reloaded !";
                            return ExecuteCommandTool.asResult(cmd,new ExecuteCommandTool.DispatchOutcome(true,"",tail));
                        });}catch(ExecuteCommandTool.DispatchFailure failure){return ExecuteCommandTool.failedResult(cmd,failure);}
            }
        });
        tools.register(new InspectEiAccessTool((node,player)->{
            assertEquals(List.of("ei reload"),observedEffects);
            assertEquals("ei.item.pocket_firefly",node);assertEquals("Tester",player);
            observedEffects.add("access");
            return new InspectEiAccessTool.Observation(PluginGrounding.State.ENABLED,PluginGrounding.State.ABSENT,
                    "TRUE",true,true,false,true);
        }));
        List<LLMResponse> sequence=List.of(
                call("read","read_config",args("path",path)),
                call("edit","edit_file",args("path",path,"old_text",original,"new_text",changed)),
                call("validate","validate_artifact",args("path",path)),
                call("reload","execute_command",args("command","ei reload")),
                call("access","inspect_ei_access",args("item_id","pocket_firefly","player","Tester")),
                finalText());
        AtomicInteger calls=new AtomicInteger();
        LLMClient model=new LLMClient(cfg,LOG){
            @Override public LLMResponse chat(JsonArray messages,JsonArray schemas,String choice,AtomicBoolean signal)throws IOException{
                int i=calls.getAndIncrement();
                assertTrue(messages.get(0).getAsJsonObject().get("content").getAsString().contains("lp=ABSENT"));
                assertTrue(schemas.toString().contains("inspect_ei_access"));
                if(i==5)assertTrue(messages.toString().contains("has_permission"));
                return sequence.get(i);
            }
        };
        AgentEngine engine=new AgentEngine(model,tools,cfg,LOG,temp.toFile(),null);
        engine.setServerGrounding(()->"Enabled plugins: ExecutableItems; ei=ENABLED; lp=ABSENT.");
        try{
            var control=new AgentEngine.PlayerTaskControl();
            var result=engine.processPlayerQuery("owner","Измени предмет на 10 секунд, остальное сохрани. Для обычного игрока Tester.","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(AgentEngine.PlayerTaskState.WAITING_VERIFICATION,control.state());
            assertEquals("gameplay_verification_pending",control.terminalReason());
            assertEquals(changed,Files.readString(file));assertEquals(List.of("ei reload","access"),observedEffects);
            assertEquals(6,calls.get());
            assertEquals(List.of("read_config","edit_file","validate_artifact","execute_command","inspect_ei_access"),
                    result.steps().stream().map(s->s.toolName()).toList());
        }finally{engine.shutdown();}
    }
}
