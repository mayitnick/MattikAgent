package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class ServerMapCompactionTest {
    @TempDir Path root;
    static JsonObject msg(String role,String content){
        JsonObject o=new JsonObject();o.addProperty("role",role);o.addProperty("content",content);return o;
    }
    @Test void localCompactionPreservesSameSnapshotAndMissionWithoutDuplicatingMap()throws Exception{
        var cfg=AgentConfig.fromMap(Map.of());Logger log=Logger.getAnonymousLogger();
        var engine=new AgentEngine(new LLMClient(cfg,log),new ToolRegistry(),cfg,log,root.toFile(),null);
        try{
            String map="Verified gameplay dirs: plugins/Skript/scripts [detected]";
            JsonObject system=msg("system","Stable policy\n"+map);
            JsonObject goal=msg("user","Original user mission: preserve cooldown");
            JsonArray messages=new JsonArray();messages.add(system);messages.add(goal);
            for(int i=0;i<20;i++){messages.add(msg("assistant","old reply "+i));messages.add(msg("user","old context "+i));}
            var compact=AgentEngine.class.getDeclaredMethod("smartCompactLocal",JsonArray.class,JsonObject.class);
            compact.setAccessible(true);
            JsonArray result=(JsonArray)compact.invoke(engine,messages,goal);
            assertTrue(result.size()<messages.size());
            assertEquals(system,result.get(0));
            assertTrue(result.toString().contains("Original user mission: preserve cooldown"));
            assertEquals(1,result.toString().split("Verified gameplay dirs",-1).length-1);
        }finally{engine.shutdown();}
    }
}
