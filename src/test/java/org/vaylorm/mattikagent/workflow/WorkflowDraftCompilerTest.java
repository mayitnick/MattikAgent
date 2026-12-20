package org.vaylorm.mattikagent.workflow;

import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowDraftCompilerTest {
    @Test void modelProducesPreviewOnly() throws Exception {
        var zone = ZoneId.of("Europe/Moscow");
        var c = new WorkflowDraftCompiler(Clock.fixed(Instant.parse("2026-12-20T20:00:00Z"), zone), zone, (instruction, input) -> {
            assertTrue(instruction.contains("2026-12-20T23:00"));
            assertEquals("Каждый день в три напомни проверить квест", input);
            return """
                    {"trigger":"daily","when":"03:00","zone":"Europe/Moscow","note":"Проверить квест"}
                    """;
        });
        assertEquals("preview daily 03:00 Europe/Moscow note Проверить квест",
                c.compile("Каждый день в три напомни проверить квест"));
    }

    @Test void refusesToolAndApprovalOutput() {
        for (String invalid : new String[] {
                "approve deadbeef",
                """
                {"trigger":"manual","note":"x","approve":true}
                """,
                """
                {"trigger":"cron","when":"03:00","zone":"UTC","note":"x"}
                """,
                """
                {"trigger":"daily","when":"99:00","zone":"UTC","note":"x"}
                """
        }) assertThrows(IllegalArgumentException.class, () -> WorkflowDraftCompiler.toPreview(invalid));
    }
}
