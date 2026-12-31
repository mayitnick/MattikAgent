package org.vaylorm.mattikagent.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.diagnostics.AgentDebugLogger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class LLMClientTransportTest {
    private static final String VALID = """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],
             "usage":{"prompt_tokens":12,"completion_tokens":3,"total_tokens":15,
                      "prompt_tokens_details":{"cached_tokens":8}}}
            """;
    private static final Logger LOG = Logger.getAnonymousLogger();

    @TempDir Path tempDir;

    @Test
    void retriesTemporaryFailureAndReportsUsageAndActualAttempt() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            if (requests.incrementAndGet() == 1) reply(exchange, 503, "{\"error\":{\"message\":\"temporary\"}}");
            else reply(exchange, 200, VALID);
        });
        try {
            AgentConfig config = config(server, false);
            try (AgentDebugLogger debug = new AgentDebugLogger(tempDir.toFile(), config, LOG)) {
                LLMClient client = new LLMClient(config, LOG, debug);
                LLMResponse response = client.chat(messages(), null, "auto", null, "task-a", 7,
                        System.currentTimeMillis() + 15_000);
                assertEquals("ok", response.getContent());
                assertEquals(2, requests.get());
                assertEquals(12, response.getPromptTokens());
                assertEquals(8, response.getCachedTokens());
                List<JsonObject> events = events(debug);
                List<JsonObject> responses = events.stream()
                        .filter(e -> "llm.response".equals(e.get("event").getAsString()))
                        .map(e -> e.getAsJsonObject("data")).toList();
                assertEquals(2, responses.size());
                assertEquals(503, responses.get(0).get("status").getAsInt());
                JsonObject success = responses.get(1);
                assertEquals(200, success.get("status").getAsInt());
                assertEquals(2, success.get("attempt").getAsInt());
                assertEquals(7, success.get("iteration").getAsInt());
                assertEquals("task-a", success.get("task_id").getAsString());
                assertEquals("stop", success.get("finish_reason").getAsString());
                assertEquals(12, success.get("prompt_tokens").getAsInt());
                assertEquals(responses.get(0).get("request_id"), success.get("request_id"));
                assertTrue(success.get("duration_ms").getAsLong() >= success.get("attempt_duration_ms").getAsLong());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wirePrefixIsStableAcrossTasksAndLogsOnlyFingerprints() throws Exception {
        var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                reply(exchange, 200, VALID);
            }
        });
        server.start();
        try {
            AgentConfig config = config(server, false);
            try (AgentDebugLogger debug = new AgentDebugLogger(tempDir.toFile(), config, LOG)) {
                LLMClient client = new LLMClient(config, LOG, debug);
                JsonArray schemas = new JsonArray();
                var schema = new JsonObject(); schema.addProperty("type", "function");
                var function = new JsonObject(); function.addProperty("name", "test_tool");
                function.add("parameters", new JsonObject()); schema.add("function", function); schemas.add(schema);
                for (String id : List.of("task-first", "task-second")) {
                    JsonArray messages = new JsonArray();
                    var system = new JsonObject(); system.addProperty("role","system");
                    system.addProperty("content","private-core-policy" + PromptCachePrefix.DYNAMIC_BOUNDARY + "map:" + id);
                    messages.add(system);
                    var user = new JsonObject(); user.addProperty("role","user"); user.addProperty("content","private-goal:" + id); messages.add(user);
                    client.chat(messages, schemas, "auto", null, id, 1, System.currentTimeMillis() + 8000);
                }
                assertEquals(2, requests.size());
                String first = requests.get(0), second = requests.get(1);
                int markerIndex = first.indexOf("DYNAMIC SERVER CONTEXT");
                assertTrue(markerIndex > 0);
                assertEquals(first.substring(0, markerIndex), second.substring(0, markerIndex));
                assertTrue(first.indexOf("\"tools\"") < first.indexOf("\"messages\""));
                var req = events(debug).stream().filter(e -> "llm.request".equals(e.get("event").getAsString()))
                        .map(e -> e.getAsJsonObject("data").getAsJsonObject("cache_prefix")).toList();
                assertEquals(2, req.size()); assertEquals(req.get(0), req.get(1));
                String log = Files.readString(debug.getLogFile().toPath());
                assertFalse(log.contains("private-core-policy")); assertFalse(log.contains("private-goal:"));
                assertTrue(log.contains("prompt_tokens_details.cached_tokens"));
                assertFalse(log.contains("transport-test-key-not-a-real-credential"));
            }
        } finally { server.stop(0); }
    }

    @Test
    void clearClientErrorCannotBeTurnedIntoRetryByBodyAndDoesNotLeakBody() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        String marker = "sensitive-private-provider-echo";
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            reply(exchange, 403, "{\"error\":{\"message\":\"rate_limit " + marker + "\",\"code\":\"insufficient_quota\"}}");
        });
        try {
            AgentConfig config = config(server, true);
            try (AgentDebugLogger debug = new AgentDebugLogger(tempDir.toFile(), config, LOG)) {
                LLMClient client = new LLMClient(config, LOG, debug);
                IOException error = assertThrows(IOException.class,
                        () -> client.chat(messages(), null, "auto", null, "task-b", 1, System.currentTimeMillis() + 8000));
                assertTrue(error.getMessage().contains("403"));
                assertEquals(1, requests.get());
                assertFalse(error.getMessage().contains(marker));
                String log = Files.readString(debug.getLogFile().toPath());
                assertFalse(log.contains(marker));
                assertTrue(log.contains("QUOTA_EXHAUSTED"));
                assertFalse(log.contains("transport-test-key-not-a-real-credential"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void quotaResponseAt429DoesNotRetry() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            reply(exchange, 429, "{\"error\":{\"code\":\"insufficient_quota\"}}");
        });
        try {
            LLMClient client = new LLMClient(config(server, false), LOG);
            IOException ex = assertThrows(IOException.class,
                    () -> client.chat(messages(), null, "auto", null, "task-quota", 1, System.currentTimeMillis() + 6000));
            assertTrue(ex.getMessage().contains("QUOTA_EXHAUSTED"));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void malformedProviderResponseIsTerminalAndExplained() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            reply(exchange, 200, "{\"choices\":[{\"message\":{\"tool_calls\":\"invalid\"}}]}");
        });
        try {
            AgentConfig config = config(server, false);
            try (AgentDebugLogger debug = new AgentDebugLogger(tempDir.toFile(), config, LOG)) {
                LLMClient client = new LLMClient(config, LOG, debug);
                IOException ex = assertThrows(IOException.class,
                        () -> client.chat(messages(), null, "auto", null, "task-invalid", 2, System.currentTimeMillis() + 5000));
                assertTrue(ex.getMessage().contains("INVALID_TOOL_CALLS"));
                assertEquals(1, requests.get());
                assertTrue(Files.readString(debug.getLogFile().toPath()).contains("INVALID_TOOL_CALLS"));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void truncatedArgumentsRemainVisibleToEngineForWholeBatchPreflight() throws Exception {
        HttpServer server = server(exchange -> reply(exchange, 200, """
                {"choices":[{"finish_reason":"length","message":{"role":"assistant","content":null,
                "tool_calls":[{"id":"call_1","function":{"name":"write_config","arguments":"{\\"path\\":\\"truncated"}}]}}]}
                """));
        try {
            LLMResponse response = new LLMClient(config(server, false), LOG).chat(messages(), null);
            assertEquals("length", response.getFinishReason());
            assertEquals(1, response.getToolCalls().size());
            assertEquals("{\"path\":\"truncated", response.getToolCalls().getFirst().argumentsJson());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void absoluteDeadlineBoundsAnInflightRequest() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            reply(exchange, 200, VALID);
        });
        try {
            LLMClient client = new LLMClient(config(server, false), LOG);
            long start = System.nanoTime();
            assertThrows(HttpTimeoutException.class,
                    () -> client.chat(messages(), null, "auto", null, "task-deadline", 1, System.currentTimeMillis() + 400));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000, "deadline did not bound HTTP wait");
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void cancelSignalCancelsInflightAndDoesNotRetry() throws Exception {
        assertInflightCancellation(false);
    }

    @Test
    void cancelAllCancelsActualInflightExchange() throws Exception {
        assertInflightCancellation(true);
    }

    private void assertInflightCancellation(boolean cancelAll) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            arrived.countDown();
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            reply(exchange, 200, VALID);
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            LLMClient client = new LLMClient(config(server, false), LOG);
            AtomicBoolean signal = new AtomicBoolean();
            var handle = executor.submit(() -> client.chat(messages(), null, "auto", signal, "task-cancel", 1,
                    System.currentTimeMillis() + 15_000));
            assertTrue(arrived.await(5, TimeUnit.SECONDS), "fake provider did not receive request");
            if (cancelAll) client.cancelAll(); else signal.set(true);
            ExecutionException ex = assertThrows(ExecutionException.class, () -> handle.get(2, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, ex.getCause());
            assertEquals(1, requests.get());
        } finally {
            release.countDown();
            executor.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void cancelDuringRetryAfterWaitDoesNotStartAnotherRequest() throws Exception {
        CountDownLatch replied = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().set("Retry-After", "20");
            reply(exchange, 429, "{\"error\":{\"code\":\"rate_limit\"}}");
            replied.countDown();
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            LLMClient client = new LLMClient(config(server, false), LOG);
            AtomicBoolean signal = new AtomicBoolean();
            var handle = executor.submit(() -> client.chat(messages(), null, "auto", signal, "task-backoff", 1,
                    System.currentTimeMillis() + 30_000));
            assertTrue(replied.await(5, TimeUnit.SECONDS));
            Thread.sleep(250);
            signal.set(true);
            ExecutionException ex = assertThrows(ExecutionException.class, () -> handle.get(2, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, ex.getCause());
            assertEquals(1, requests.get());
        } finally {
            executor.shutdownNow();
            server.stop(0);
        }
    }

    private static AgentConfig config(HttpServer server, boolean payloads) {
        return AgentConfig.fromMap(Map.of("llm", Map.of(
                "base_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "api_key", "transport-test-key-not-a-real-credential",
                "model", "test-model", "timeout_seconds", 10),
                "security", Map.of("debug_log_payloads", payloads)));
    }

    private static JsonArray messages() {
        JsonArray list = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "synthetic");
        list.add(user);
        return list;
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                handler.handle(exchange);
            }
        });
        server.start();
        return server;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static List<JsonObject> events(AgentDebugLogger debug) throws IOException {
        return Files.readAllLines(debug.getLogFile().toPath()).stream()
                .map(line -> JsonParser.parseString(line).getAsJsonObject()).toList();
    }
}
