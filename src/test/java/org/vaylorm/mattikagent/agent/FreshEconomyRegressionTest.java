package org.vaylorm.mattikagent.agent;
import com.google.gson.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class FreshEconomyRegressionTest {
    @TempDir Path temp;
    private AgentEngine engine() {
        AgentConfig cfg = AgentConfig.fromMap(Map.of("agent", Map.of(
            "mode", "economy", "pruning", Map.of("keep_recent_tools", 2, "retain_read_configs", true, "max_tool_chars", 4000))));
        // Null transport; no provider can be invoked in these direct method tests.
        return new AgentEngine(null, new ToolRegistry(), cfg, Logger.getAnonymousLogger(), temp.toFile(), null);
    }
    private static JsonObject obj(Object... fields) {
        JsonObject o = new JsonObject();
        for(int i=0;i<fields.length;i+=2) {
            String key=(String)fields[i]; Object v=fields[i+1];
            if(v instanceof Number n)o.addProperty(key,n);
            else if(v instanceof Boolean b)o.addProperty(key,b);
            else o.addProperty(key,v.toString());
        }
        return o;
    }
    private static JsonArray history() {
        JsonArray m=new JsonArray(); m.add(obj("role","system","content","policy"));
        m.add(obj("role","user","content","earlier topic"));
        m.add(obj("role","assistant","content","earlier answer"));
        m.add(obj("role","user","content","inspect issue")); return m;
    }
    private static void add(JsonArray m,String id,String name,JsonObject args,JsonObject result) {
        JsonObject call=obj("id",id,"type","function");
        call.add("function",obj("name",name,"arguments",args.toString()));
        JsonArray calls=new JsonArray();calls.add(call);
        JsonObject assistant=obj("role","assistant");assistant.add("tool_calls",calls);m.add(assistant);
        m.add(obj("role","tool","name",name,"tool_call_id",id,"content",result.toString()));
    }
    private static JsonObject result(JsonArray m,String id) {
        for(JsonElement e:m) {
            JsonObject o=e.getAsJsonObject();
            if(o.has("tool_call_id") && o.get("tool_call_id").getAsString().equals(id))
                return JsonParser.parseString(o.get("content").getAsString()).getAsJsonObject();
        }
        throw new AssertionError("Missing complete group "+id);
    }
    @Test void firstFreshToolTurnMustSurviveWithPriorDialogue() {
        JsonArray m=history();
        add(m,"a","get_server_logs",obj("query","report"),
             obj("success",true,"lines_count",1,"logs","unique exact parse error marker"));
        JsonObject payload=result(engine().buildPrunedMessagesForEconomy(m),"a");
        assertTrue(payload.has("logs") && payload.get("logs").getAsString().contains("unique exact parse error marker"),
             "first fresh result lost: "+payload);
    }
    @Test void sameVersionNarrowerReadMustNotDiscardUncoveredEarlierLines() {
        JsonArray m=history();
        add(m,"broad","read_config",obj("path","plugins/report.sk","offset",1,"limit",3),
            obj("success",true,"path","plugins/report.sk","offset",1,"limit",3,"lines_read",3,"total_lines",3,"version","synthetic-v1","content","1: first\n2: second\n3: NEEDED_LATER"));
        add(m,"narrow","read_config",obj("path","plugins/report.sk","offset",1,"limit",1),
            obj("success",true,"path","plugins/report.sk","offset",1,"limit",1,"lines_read",1,"total_lines",3,"version","synthetic-v1","content","1: first","has_more",true));
        add(m,"log","get_server_logs",obj("query","report"),obj("success",true,"logs","syntax error"));
        JsonObject payload=result(engine().buildPrunedMessagesForEconomy(m),"broad");
        assertTrue(payload.has("content") && payload.get("content").getAsString().contains("NEEDED_LATER"),
            "same version but noncovered lines lost: "+payload);
    }
    @Test void failedWriteWithPathAndNoncommitMustNotInvalidateGoodRead() {
        JsonArray m=history();
        add(m,"good","read_config",obj("path","plugins/report.sk","offset",1,"limit",1),
            obj("success",true,"path","plugins/report.sk","offset",1,"limit",1,"lines_read",1,"version","synthetic-v1","content","1: OLD_STILL_ON_DISK"));
        // Model-side fixture for any tool returning path on explicit noncommitted failure.
        add(m,"failed","edit_file",obj("path","plugins/report.sk"),
            obj("success",false,"write_committed",false,"path","plugins/report.sk","error","synthetic mismatch"));
        add(m,"log","get_server_logs",obj("query","report"),obj("success",true,"logs","syntax error"));
        JsonObject payload=result(engine().buildPrunedMessagesForEconomy(m),"good");
        assertTrue(payload.has("content") && payload.get("content").getAsString().contains("OLD_STILL_ON_DISK"),
            "explicit failed write invalidated read: "+payload);
    }
}