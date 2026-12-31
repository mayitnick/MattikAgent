package org.vaylorm.mattikagent.agent;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class OvernightProviderRecoveryTest {
    @TempDir Path temp;
    private static final String VALID = """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Analysis finished."}}],
             "usage":{"prompt_tokens":12,"completion_tokens":3,"total_tokens":15}}
            """;

    @Test void fourAttemptsAcrossTransientProviderFailureAreOneLogicalRun() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions", exchange -> {
            int n = requests.incrementAndGet();
            byte[] body=(n<=3?"{\"error\":{\"message\":\"temporary\"}}":VALID).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(n<=3?504:200,body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        AgentEngine engine=null;
        try {
            AgentConfig config=configuration(server);
            Logger logger=Logger.getAnonymousLogger();
            engine=new AgentEngine(new LLMClient(config,logger),new ToolRegistry(),config,logger,temp.toFile(),null);
            var control=new AgentEngine.PlayerTaskControl();
            List<String> statuses=new CopyOnWriteArrayList<>();
            var result=engine.processPlayerQuery("owner","Analyze the project","admin",
                    (status,steps)->statuses.add(status),control).get(40,TimeUnit.SECONDS);
            assertEquals(4,requests.get());
            assertEquals(AgentEngine.PlayerTaskState.DONE,control.state());
            assertEquals(15,result.totalTokens());
            assertTrue(statuses.stream().anyMatch(x->x.contains("Попробую снова через")));
        } finally { if(engine!=null)engine.shutdown(); server.stop(0); }
    }

    @Test void permanentQuotaParksOnceWithoutRetrying() throws Exception {
        AtomicInteger requests=new AtomicInteger();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions",exchange->{
            requests.incrementAndGet();
            byte[] body="{\"error\":{\"code\":\"insufficient_quota\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429,body.length);
            exchange.getResponseBody().write(body);exchange.close();
        });
        server.start();
        AgentEngine engine=null;
        try {
            AgentConfig config=configuration(server);
            Logger logger=Logger.getAnonymousLogger();
            engine=new AgentEngine(new LLMClient(config,logger),new ToolRegistry(),config,logger,temp.toFile(),null);
            var control=new AgentEngine.PlayerTaskControl();
            var result=engine.processPlayerQuery("owner","Analyze","admin",null,control).get(5,TimeUnit.SECONDS);
            assertEquals(1,requests.get());
            assertEquals(AgentEngine.PlayerTaskState.PAUSED,control.state());
            assertEquals("provider:HTTP_429:QUOTA_EXHAUSTED",control.terminalReason());
            assertTrue(result.content().contains("баланс")); assertFalse(result.content().contains("QUOTA_EXHAUSTED"));
            assertTrue(engine.latestPausedTaskId("owner","owner").isPresent());
        } finally { if(engine!=null)engine.shutdown();server.stop(0); }
    }

    private static AgentConfig configuration(HttpServer server) {
        return AgentConfig.fromMap(Map.of("llm",Map.of(
                "base_url","http://127.0.0.1:"+server.getAddress().getPort()+"/v1",
                "api_key","local-test-not-a-secret","auto_model_limits",false,"step_delay_ms",0),
                "agent",Map.of("react",Map.of("max_model_calls",1))));
    }
}
