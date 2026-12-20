package org.vaylorm.mattikagent.commands;

import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.agent.AgentEngine;

import static org.junit.jupiter.api.Assertions.*;

class GameTaskTextTest {
    @Test
    void wrapsLargeReportsWithoutBreakingSurrogates() {
        var lines = GameTaskText.reportLines("🦊".repeat(69));
        assertEquals(2, lines.size());
        assertEquals("🦊".repeat(68), lines.get(0));
        assertEquals("🦊", lines.get(1));
        assertTrue(GameTaskText.reportLines("x".repeat(41_000)).getLast().contains("сокращён"));
    }

    @Test
    void keepsPreviewShortAndPlain() {
        assertEquals("Итог готов", GameTaskText.preview("### **Итог**\n`готов`"));
        assertTrue(GameTaskText.preview("слишком ".repeat(80)).endsWith("…"));
    }

    @Test
    void stoppingOneControlDoesNotStopAnother() {
        var first = new AgentEngine.PlayerTaskControl();
        var second = new AgentEngine.PlayerTaskControl();
        first.cancel();
        assertTrue(first.isStopping());
        assertFalse(second.isStopping());
    }
}
