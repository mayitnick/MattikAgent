package org.vaylorm.mattikagent.llm;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.config.AgentConfig;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class ModelLimitsTest {
    private static final String METADATA = """
            {"data":[{"id":"deepseek-v4.1-flash-1214",
              "contextWindow":1048576,"context_length":1048576,"context_window":1048576,
              "max_context_tokens":1048576,"max_input_tokens":1048576,
              "max_output_tokens":393216,"max_tokens":393216}]}
            """;
    @Test void exactMatchUsesOutputAndAllowsEightyPercentPrompt() {
        var limits = LLMClient.parseModelLimits(METADATA, "deepseek-v4.1-flash-1214", 32768);
        assertEquals(393216, limits.outputTokens());
        assertEquals(1048576, limits.contextTokens());
        assertEquals(838860, limits.safeInputTokens(true));
        assertEquals(393216, limits.outputForEstimatedInput(200000));
        assertEquals(188745, limits.outputForEstimatedInput(838860));
        var absent = LLMClient.parseModelLimits(METADATA, "deepseek-v4.1-flash-1017", 32768);
        assertEquals(32768, absent.outputTokens());
        assertFalse(absent.hasContext());
    }

    @Test void noAmbiguousMaxTokensOrConflictingLimits() {
        var ambiguous = LLMClient.parseModelLimits("""
                {"data":[{"id":"m","context_length":100000,"max_tokens":90000}]}
                ""","m",2048);
        assertEquals(2048, ambiguous.outputTokens());
        assertEquals(100000, ambiguous.contextTokens());
        var conflicting = LLMClient.parseModelLimits("""
                {"data":[{"id":"m","context_length":100000,"contextWindow":200000,"max_output_tokens":90000}]}
                ""","m",2048);
        assertFalse(conflicting.hasContext());
        assertEquals(2048, conflicting.outputTokens());
    }

    @Test void cacheOncePerExactModelAndRespectOptOut() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/v1/models", exchange -> {
            requests.incrementAndGet();
            byte[] data = METADATA.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        try {
            var cfg = AgentConfig.fromMap(Map.of("llm", Map.of(
                    "base_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions",
                    "model", "deepseek-v4.1-flash-1214", "api_key","test-only")));
            var client = new LLMClient(cfg, Logger.getAnonymousLogger());
            assertEquals(393216, client.resolveModelLimits(new AtomicBoolean(), Long.MAX_VALUE).outputTokens());
            assertEquals(393216, client.resolveModelLimits(new AtomicBoolean(), Long.MAX_VALUE).outputTokens());
            assertEquals(1, requests.get());
            assertThrows(InterruptedException.class,
                    () -> client.resolveModelLimits(new AtomicBoolean(true), Long.MAX_VALUE));
            var disabled = AgentConfig.fromMap(Map.of("llm", Map.of(
                    "base_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "model", "deepseek-v4.1-flash-1214", "auto_model_limits", false, "max_tokens", 1536)));
            assertEquals(1536, new LLMClient(disabled, Logger.getAnonymousLogger())
                    .resolveModelLimits(new AtomicBoolean(), Long.MAX_VALUE).outputTokens());
            assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }
}