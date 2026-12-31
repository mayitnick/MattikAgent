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
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class LiveTokenSnapshotTest {
    @TempDir Path temp;

    @Test void liveTokenSnapshotReflectsProviderUsageBeforeToolExecutionAndMatchesCurrentRunTotal() throws Exception {
        var config = AgentConfig.fromMap(Map.of("llm", Map.of("step_delay_ms",0)));
        var control = new AgentEngine.PlayerTaskControl();
        var reads = new AtomicInteger();
        var observed = new AtomicLong(-1);
        var registry = new ToolRegistry();
        registry.register(new AgentTool() {
            public String getName() { return "probe_read"; }
            public String getDescription() { return "Synthetic read"; }
            public JsonObject getParametersSchema() {
                JsonObject result = new JsonObject(); result.addProperty("type","object"); return result;
            }
            public JsonObject execute(JsonObject input) {
                observed.set(control.totalTokens());
                JsonObject result = new JsonObject(); result.addProperty("success",true); return result;
            }
        });
        var fake = new LLMClient(config, Logger.getAnonymousLogger()) {
            @Override public ModelLimits resolveModelLimits(AtomicBoolean s,long d) {
                return new ModelLimits(8192,128000,128000,"synthetic");
            }
            @Override public LLMResponse chat(JsonArray messages,JsonArray tools,String choice,AtomicBoolean signal) {
                boolean tool = reads.getAndIncrement() == 0;
                long prompt = tool ? 100 : 12, completion = tool ? 25 : 3;
                JsonObject raw = new JsonObject(); raw.addProperty("role","assistant"); raw.addProperty("content",tool ? "" : "Observed.");
                return new LLMResponse(tool ? "" : "Observed.", tool
                        ? List.of(new LLMResponse.ToolCall("probe","probe_read","{}")) : List.of(),
                        raw,prompt,completion,prompt+completion,0,false,tool?"tool_calls":"stop");
            }
        };
        var engine = new AgentEngine(fake, registry, config, Logger.getAnonymousLogger(), temp.toFile(), null);
        assertEquals(0,control.totalTokens());
        var result = engine.processPlayerQuery("player_test","Inspect","test",null,control).get(5,TimeUnit.SECONDS);
        assertEquals(125,observed.get());
        assertEquals(140,result.totalTokens());
        assertEquals(result.totalTokens(),control.totalTokens());
    }
}
