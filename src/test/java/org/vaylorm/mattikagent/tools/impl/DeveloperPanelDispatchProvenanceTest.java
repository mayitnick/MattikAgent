package org.vaylorm.mattikagent.tools.impl;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DeveloperPanelDispatchProvenanceTest {
    @Test void tracksNestedCallsAndClearsAfterException() throws Exception {
        assertFalse(ExecuteCommandTool.isAgentDispatchInProgress());
        assertTrue(ExecuteCommandTool.withAgentDispatch(() -> {
            assertTrue(ExecuteCommandTool.isAgentDispatchInProgress());
            assertTrue(ExecuteCommandTool.withAgentDispatch(ExecuteCommandTool::isAgentDispatchInProgress));
            return ExecuteCommandTool.isAgentDispatchInProgress();
        }));
        assertFalse(ExecuteCommandTool.isAgentDispatchInProgress());
        assertThrows(IllegalStateException.class, () -> ExecuteCommandTool.withAgentDispatch(() -> {throw new IllegalStateException();}));
        assertFalse(ExecuteCommandTool.isAgentDispatchInProgress());
    }
}
