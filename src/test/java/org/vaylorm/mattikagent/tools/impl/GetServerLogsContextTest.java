package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import java.nio.file.*;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class GetServerLogsContextTest {
    @TempDir Path temp;
    private static final String LOG="[00:01:00] [Server thread/INFO]: [Skript] Reloading p0_labreport.sk...\n"
        +"[00:01:00] [Server thread/INFO]: Line 1: (p0_labreport.sk)\n"
        +"[00:01:00] [Server thread/INFO]:     Unknown type 'текст'\n"
        +"[00:01:00] [Server thread/INFO]:     Authorization: Bearer secret-test-value\n"
        +"[00:01:01] [Server thread/INFO]:     Encountered 1 error while reloading p0_labreport.sk! (10ms)\n";
    private JsonObject query(String file, Integer context,int lines)throws Exception{
        var tool=new GetServerLogsTool(temp.toFile(),AgentConfig.fromMap(Map.of()));
        var args=new JsonObject();args.addProperty("log_file",file);args.addProperty("query","p0_labreport");
        if(context!=null)args.addProperty("context_lines",context);args.addProperty("lines",lines);
        return tool.execute(args);
    }
    @Test void contextualSearchKeepsDiagnosticAndRedacts()throws Exception{
        var dir=Files.createDirectories(temp.resolve("logs"));Files.writeString(dir.resolve("latest.log"),LOG);
        var result=query("latest.log",null,20);
        assertTrue(result.get("success").getAsBoolean());assertEquals(5,result.get("lines_count").getAsInt());
        assertTrue(result.toString().contains("Unknown type"));assertFalse(result.toString().contains("secret-test-value"));
        var exact=query("latest.log",0,20);
        assertFalse(exact.toString().contains("Unknown type"));
        assertEquals(3,exact.get("lines_count").getAsInt());
    }
    @Test void gzipSameContextAndOverlapDeduplicated()throws Exception{
        var dir=Files.createDirectories(temp.resolve("logs"));
        try(var stream=new GZIPOutputStream(Files.newOutputStream(dir.resolve("old.log.gz")))){
            stream.write(LOG.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        var result=query("old.log.gz",3,20);
        assertEquals(5,result.get("lines_count").getAsInt());assertTrue(result.toString().contains("Unknown type"));
    }
    @Test void hugeLinesAreBoundedAndLatestContextRetained()throws Exception{
        var dir=Files.createDirectories(temp.resolve("logs"));
        Files.writeString(dir.resolve("latest.log"),("p0_labreport "+"x".repeat(50000)+"\n").repeat(5)+LOG);
        var result=query("latest.log",3,10);
        assertTrue(result.get("truncated").getAsBoolean());
        assertTrue(result.toString().length()<18000);
        assertTrue(result.toString().contains("Unknown type"));
    }
}
