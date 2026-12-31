package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class ToolBatchExecutorTest {
    private static LLMResponse.ToolCall call(String id, String name, String args) {
        return new LLMResponse.ToolCall(id, name, args);
    }

    private static void register(ToolRegistry registry, String name, String... requiredFields) {
        registry.register(new AgentTool() {
            public String getName() { return name; }
            public String getDescription() { return "test tool"; }
            public JsonObject getParametersSchema() {
                JsonObject result = new JsonObject();
                JsonObject properties = new JsonObject();
                JsonArray required = new JsonArray();
                result.addProperty("type", "object");
                for (String name : requiredFields) {
                    JsonObject property = new JsonObject();
                    property.addProperty("type", "string");
                    properties.add(name, property);
                    required.add(name);
                }
                result.add("properties", properties);
                result.add("required", required);
                return result;
            }
            public JsonObject execute(JsonObject args) { throw new AssertionError("Validation must not execute a tool"); }
        });
    }

    @Test
    void rejectsWholeGroupWhenAnyCallIsPartialOrLengthTruncated() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, "write_config", "path", "content");
        LLMResponse.ToolCall valid = call("one", "write_config", "{\"path\":\"a.yml\",\"content\":\"ok\"}");
        LLMResponse.ToolCall truncated = call("two", "write_config", "{\"content\":\"PRIVATE-ARGUMENT");
        AtomicInteger executed = new AtomicInteger();
        String failure = ToolBatchExecutor.validate(List.of(valid, truncated), "tool_calls", registry, 4096);
        assertNotNull(failure);
        assertTrue(failure.startsWith("INVALID_ARGUMENT_JSON:"));
        assertFalse(failure.contains("PRIVATE-ARGUMENT"));
        if (failure == null) ToolBatchExecutor.execute(List.of(valid, truncated), item -> executed.incrementAndGet(), () -> false);
        assertEquals(0, executed.get());
        assertTrue(ToolBatchExecutor.validate(List.of(valid), "length", registry, 4096).startsWith("TRUNCATED_RESPONSE:"));
        assertNull(ToolBatchExecutor.validate(List.of(valid), "tool_calls", registry, 4096));
    }

    @Test
    void refusesAllCallsWithoutExplicitCompleteToolFinish() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, "read_config", "path");
        register(registry, "write_config", "path", "content");
        var calls = List.of(call("read", "read_config", "{\"path\":\"a.yml\"}"),
                call("write", "write_config", "{\"path\":\"a.yml\",\"content\":\"private-argument\"}"));
        AtomicInteger executed = new AtomicInteger();
        for (String reason : new String[]{ "length", "content_filter", "vendor_unknown", null,
                "", "stop", "function_call", "error", "TOOL_CALLS", "private-provider-reason" }) {
            String failure = ToolBatchExecutor.validate(calls, reason, registry, 4096);
            assertNotNull(failure, String.valueOf(reason));
            assertFalse(failure.contains("private-argument"));
            assertFalse(failure.contains("private-provider-reason"));
            if (failure == null) ToolBatchExecutor.execute(calls, item -> executed.incrementAndGet(), () -> false);
        }
        assertEquals(0, executed.get());
        assertTrue(ToolBatchExecutor.validate(calls, "length", registry, 4096).startsWith("TRUNCATED_RESPONSE:"));
        assertTrue(ToolBatchExecutor.validate(calls, "content_filter", registry, 4096).startsWith("CONTENT_FILTERED_RESPONSE:"));
        assertTrue(ToolBatchExecutor.validate(calls, "vendor_unknown", registry, 4096).startsWith("UNCONFIRMED_TOOL_BATCH:"));
        assertNull(ToolBatchExecutor.validate(calls, "tool_calls", registry, 4096));
        assertEquals(List.of(1, 2), ToolBatchExecutor.execute(calls, item -> executed.incrementAndGet(), () -> false));
    }
    @Test
    void refusesUnknownToolsNonObjectsDuplicateIdsOversizeAndMissingFields() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, "read_config", "path");
        LLMResponse.ToolCall valid = call("id", "read_config", "{\"path\":\"a.yml\"}");
        assertTrue(ToolBatchExecutor.validate(List.of(call("id", "unknown-private-tool", "{}")), "tool_calls", registry, 4096)
                .startsWith("UNKNOWN_TOOL:"));
        assertFalse(ToolBatchExecutor.validate(List.of(call("id", "unknown-private-tool", "{}")), "tool_calls", registry, 4096)
                .contains("unknown-private-tool"));
        for (String nonObject : List.of("[]", "null", "\"hello\"", "{path:'bad'}", "{}{}", "")) {
            assertTrue(ToolBatchExecutor.validate(List.of(call("id", "read_config", nonObject)), "tool_calls", registry, 4096)
                    .startsWith("INVALID_ARGUMENT_JSON:"), nonObject);
        }
        assertTrue(ToolBatchExecutor.validate(List.of(valid, valid), "tool_calls", registry, 4096).startsWith("INVALID_CALL_ID:"));
        assertTrue(ToolBatchExecutor.validate(List.of(valid), "tool_calls", registry, 3).startsWith("ARGUMENTS_TOO_LARGE:"));
        for (String missing : List.of("{}", "{\"path\":null}", "{\"path\":\"  \"}", "{\"path\":[]}")) {
            assertTrue(ToolBatchExecutor.validate(List.of(call("id", "read_config", missing)), "tool_calls", registry, 4096)
                    .startsWith("MISSING_OR_INVALID_REQUIRED_FIELD:"), missing);
        }
    }

    @Test
    void acceptsOnlyRealToolSpecificAliasesAndMeaningfulEmptyOrStructuredValues() {
        ToolRegistry registry = new ToolRegistry();
        register(registry, "read_config", "path");
        register(registry, "grep_files", "path", "query");
        register(registry, "write_config", "path", "content");
        register(registry, "edit_file", "path", "old_text", "new_text");
        register(registry, "inspect_archive", "archive_path");
        register(registry, "save_skill", "name", "description", "content");
        register(registry, "load_skill", "name");
        register(registry, "patch_yaml_config", "path", "key", "value");
        assertNull(ToolBatchExecutor.validate(List.of(
                call("1", "read_config", "{\"filePath\":\"a.yml\"}"),
                call("2", "write_config", "{\"file\":\"b.yml\",\"text\":\"\"}"),
                call("3", "edit_file", "{\"file_path\":\"c.yml\",\"oldText\":\"old\",\"newText\":\"\"}"),
                call("4", "inspect_archive", "{\"archivePath\":\"plugin.jar\"}"),
                call("5", "save_skill", "{\"skill\":\"s\",\"desc\":\"desc\",\"guide\":\"guide\"}"),
                call("6", "load_skill", "{\"id\":\"s\"}"),
                call("7", "patch_yaml_config", "{\"file\":\"c.yml\",\"key\":\"a\",\"value\":[1,2]}"),
                call("8", "patch_yaml_config", "{\"file\":\"c.yml\",\"key\":\"a\",\"value\":null}")), "tool_calls", registry, 4096));
        assertNotNull(ToolBatchExecutor.validate(List.of(call("id", "grep_files", "{\"filePath\":\"a.yml\",\"query\":\"x\"}")), "tool_calls", registry, 4096));
        assertNotNull(ToolBatchExecutor.validate(List.of(call("id", "edit_file", "{\"path\":\"a.yml\",\"old_text\":\"\",\"new_text\":\"new\"}")), "tool_calls", registry, 4096));
        assertNotNull(ToolBatchExecutor.validate(List.of(call("id", "patch_yaml_config", "{\"path\":\"a.yml\",\"key\":\"x\"}")), "tool_calls", registry, 4096));
    }

    @Test
    void serializesSameFileChangesWithinAndAcrossConcurrentTasks(@TempDir Path temp) throws Exception {
        Path file = temp.resolve("config.yml");
        Files.writeString(file, "");
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        Function<LLMResponse.ToolCall, String> modify = item -> {
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                String snap = Files.readString(file);
                // Simulate ordinary read-modify-write work that loses updates when overlapped.
                Thread.sleep(35);
                Files.writeString(file, snap + item.id());
                return item.id();
            } catch (java.io.IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } finally {
                active.decrementAndGet();
            }
        };
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                await(start);
                return ToolBatchExecutor.execute(List.of(call("A", "edit_file", "{}"), call("B", "edit_file", "{}")), modify, () -> false);
            });
            var second = pool.submit(() -> {
                await(start);
                return ToolBatchExecutor.execute(List.of(call("C", "edit_file", "{}"), call("D", "edit_file", "{}")), modify, () -> false);
            });
            start.countDown();
            assertEquals(List.of("A", "B"), first.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("C", "D"), second.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, maxActive.get());
        String result = Files.readString(file);
        assertTrue(result.equals("ABCD") || result.equals("CDAB"), result);
    }

    @Test
    void parallelizesIndependentPureReadsWithinBoundAndKeepsProviderOrder() {
        CountDownLatch entered = new CountDownLatch(2);
        List<String> results = ToolBatchExecutor.execute(List.of(call("first", "read_config", "{}"), call("second", "grep_files", "{}")), item -> {
            entered.countDown();
            await(entered); // Both must actually be active, not merely queued.
            if (item.id().equals("first")) {
                try { Thread.sleep(30); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
            }
            return item.id();
        }, () -> false);
        assertEquals(List.of("first", "second"), results);
    }

    @Test
    void readAndWriteGroupsNeverOverlap() throws Exception {
        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        CountDownLatch readerEntered = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writer = pool.submit(() -> ToolBatchExecutor.execute(List.of(call("w", "execute_command", "{}")), item -> {
                writerEntered.countDown();
                await(releaseWriter);
                return item.id();
            }, () -> false));
            await(writerEntered);
            var reader = pool.submit(() -> ToolBatchExecutor.execute(List.of(call("r", "read_config", "{}")), item -> {
                readerEntered.countDown();
                return item.id();
            }, () -> false));
            try { assertFalse(readerEntered.await(150, TimeUnit.MILLISECONDS)); }
            finally { releaseWriter.countDown(); }
            assertEquals(List.of("w"), writer.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("r"), reader.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void cancellationStopsBeforeTheNextMutationAndReturnsOnlyCompletedResults() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<String> executed = new ArrayList<>();
        List<String> outcomes = ToolBatchExecutor.execute(List.of(call("w1", "edit_file", "{}"), call("w2", "edit_file", "{}")), item -> {
            executed.add(item.id());
            cancelled.set(true);
            return item.id();
        }, cancelled::get);
        assertEquals(List.of("w1"), outcomes);
        assertEquals(List.of("w1"), executed);
        assertTrue(ToolBatchExecutor.execute(List.of(call("w3", "edit_file", "{}")), item -> {
            throw new AssertionError("Cancelled mutation executed");
        }, cancelled::get).isEmpty());
    }

    @Test
    void queuedMutationCannotStartAfterCancellationWhileWaitingForLock() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicInteger invoked = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var current = pool.submit(() -> ToolBatchExecutor.execute(List.of(call("first", "edit_file", "{}")), item -> {
                entered.countDown();
                await(release);
                return item.id();
            }, () -> false));
            await(entered);
            var queued = pool.submit(() -> {
                waiterStarted.countDown();
                return ToolBatchExecutor.execute(List.of(call("next", "edit_file", "{}")), item -> invoked.incrementAndGet(), cancelled::get);
            });
            await(waiterStarted);
            try {
                cancelled.set(true);
                assertTrue(queued.get(3, TimeUnit.SECONDS).isEmpty());
                assertEquals(0, invoked.get());
            } finally {
                release.countDown();
            }
            assertEquals(List.of("first"), current.get(5, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for test peer"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
}