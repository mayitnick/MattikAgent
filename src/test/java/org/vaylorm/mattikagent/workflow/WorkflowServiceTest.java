package org.vaylorm.mattikagent.workflow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowServiceTest {
    @TempDir Path temp;
    private static final String OWNER = "paper-console";
    private static final String OTHER = "other-operator";

    @Test void commandApprovalAndDuplicateSurviveRestart() throws Exception {
        Path db = temp.resolve("state.json");
        var clock = new TestClock("2026-12-20T23:59:30Z");
        String id;
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            id = draft(s, "manual note Проверить квест");
            assertTrue(s.handle(OWNER, "list", "list").contains("нет"));
            assertTrue(s.handle(OTHER, "x", "approve " + id).contains("недоступен"));
        }
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            assertTrue(s.handle(OWNER, "a", "approve " + id).contains("включён"));
            assertTrue(s.handle(OWNER, "a2", "approve " + id).contains("недоступен"));
            assertTrue(s.handle(OWNER, "r1", "run " + id).contains("выполнен"));
        }
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            assertTrue(s.handle(OWNER, "r1", "run " + id).contains("уже обработан"));
            assertEquals(1, s.handle(OWNER, "i1", "inbox").lines().count());
            assertTrue(s.handle(OWNER, "i1", "inbox").contains("Проверить квест"));
            assertFalse(s.handle(OTHER, "i2", "inbox").contains("Проверить"));
            assertTrue(s.handle(OWNER, "p1", "pause " + id).contains("паузу"));
            assertTrue(s.handle(OWNER, "r2", "run " + id).contains("паузе"));
        }
    }

    @Test void dailyRestartCoalescesAndOnceSkipsPastGrace() throws Exception {
        Path db = temp.resolve("state.json");
        var clock = new TestClock("2026-12-20T23:59:30Z");
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            approve(s, draft(s, "daily 03:00 Europe/Moscow note Сводка"));
            approve(s, draft(s, "once 2026-12-21T03:01 Europe/Moscow note Просроченный"));
        }
        clock.now = Instant.parse("2026-12-23T00:02:00Z");
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            s.tick();
            s.tick();
            assertEquals(1, s.handle(OWNER, "i", "inbox").lines().count());
            assertTrue(s.handle(OWNER, "i", "inbox").contains("Сводка"));
            assertFalse(s.handle(OWNER, "i", "inbox").contains("Просроченный"));
            assertTrue(s.handle(OWNER, "l", "list").contains("пропущен"));
        }
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            s.tick();
            assertEquals(1, s.handle(OWNER, "i", "inbox").lines().count());
        }
    }

    @Test void summerGapSkippedAndFallOverlapRunsOnlyAtEarlierOffset() {
        var s = WorkflowService.parse("daily 02:30 Europe/Berlin note Тест");
        assertEquals(Instant.parse("2026-03-30T00:30:00Z"),
                WorkflowService.next(s, Instant.parse("2026-03-28T15:00:00Z")).orElseThrow());
        assertEquals(Instant.parse("2026-10-25T00:30:00Z"),
                WorkflowService.next(s, Instant.parse("2026-10-24T15:00:00Z")).orElseThrow());
        assertEquals(Instant.parse("2026-10-26T01:30:00Z"),
                WorkflowService.next(s, Instant.parse("2026-10-25T01:00:00Z")).orElseThrow());
    }

    @Test void approvedSourcePersistsCursorAndDoesNotLeakAfterRevocation() throws Exception {
        Path db = temp.resolve("state.json");
        var clock = new TestClock("2026-12-20T23:59:30Z");
        class Fixture implements WorkflowService.ApprovedSource {
            boolean allowed = true;
            String observedCursor;
            int calls;
            @Override public boolean mayRead(String actor, String key) {
                return allowed && actor.equals(OWNER) && key.equals("admin-todo");
            }
            @Override public WorkflowService.SourceBatch read(String actor, String key, String cursor, int limit) {
                calls++;
                observedCursor = cursor;
                assertTrue(limit <= 15);
                return new WorkflowService.SourceBatch("msg-123",
                        List.of(new WorkflowService.SourceItem("fixture:msg-123", "Проверить награду")));
            }
        }
        Fixture f = new Fixture();
        String id;
        try (var s = new WorkflowService(db, clock, f)) {
            id = draft(s, "manual source admin-todo");
            approve(s, id);
            s.handle(OWNER, "r1", "run " + id);
            assertEquals("", f.observedCursor);
        }
        try (var s = new WorkflowService(db, clock, f)) {
            s.handle(OWNER, "r2", "run " + id);
            assertEquals("msg-123", f.observedCursor);
            assertEquals(1, s.handle(OWNER, "i", "inbox").lines().count());
            assertTrue(s.handle(OWNER, "i", "inbox").contains("fixture:msg-123"));
            assertFalse(s.handle(OTHER, "i", "inbox").contains("Проверить"));
            f.allowed = false;
            assertFalse(s.handle(OWNER, "i", "inbox").contains("Проверить"));
            assertTrue(s.handle(OWNER, "r3", "run " + id).contains("приостановлен"));
            assertEquals(2, f.calls);
        }
    }

    @Test void failsClosedForExpiredDraftUnknownSourceAndCorruptState() throws Exception {
        Path db = temp.resolve("state.json");
        var clock = new TestClock("2026-12-20T23:00:00Z");
        try (var s = new WorkflowService(db, clock, WorkflowService.noSource())) {
            assertTrue(s.handle(OWNER, "x", "preview manual source random").contains("недоступен"));
            assertTrue(s.handle(OWNER, "x", "preview manual shell reboot").contains("Некорректный"));
            String id = draft(s, "manual note Тест");
            clock.now = clock.now.plusSeconds(600);
            assertTrue(s.handle(OWNER, "x", "approve " + id).contains("недоступен"));
            assertThrows(IOException.class, () -> new WorkflowService(db, clock, WorkflowService.noSource()));
        }
        Files.writeString(db, "{broken");
        assertThrows(IOException.class, () -> new WorkflowService(db, clock, WorkflowService.noSource()));
    }

    private static String draft(WorkflowService s, String args) {
        String result = s.handle(OWNER, "d", "preview " + args);
        assertTrue(result.startsWith("Черновик "), result);
        return result.lines().findFirst().orElseThrow().substring("Черновик ".length());
    }
    private static void approve(WorkflowService s, String id) {
        String result = s.handle(OWNER, "a", "approve " + id);
        assertTrue(result.contains("включён"), result);
    }
    private static final class TestClock extends Clock {
        private Instant now;
        TestClock(String now) { this.now = Instant.parse(now); }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
