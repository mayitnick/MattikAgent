package org.vaylorm.mattikagent.diagnostics;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class InteractivePanelCommandGateTest {
    @Test void exactManualEventActorCodeExpiryAndOneUse(){
        AtomicLong time=new AtomicLong(100);
        InteractivePanelCommandGate gate=new InteractivePanelCommandGate(time::get);
        String[] args={"webpanel","approve","ABCxyz"};
        assertFalse(gate.consume("console",args));
        gate.offer("console"," /MattikAgent:Ai WEBPANEL APPROVE ABCxyz ");
        assertFalse(gate.consume("player",args));
        assertTrue(gate.consume("console",args));
        assertFalse(gate.consume("console",args));
        gate.offer("console","agent webpanel approve ABCxyz");
        assertFalse(gate.consume("console",new String[]{"webpanel","approve","abcxyz"}));
        gate.offer("console","agent webpanel approve ABCxyz");
        time.addAndGet(2_000_000_001L);
        assertFalse(gate.consume("console",args));
    }
    @Test void directAliasesAndCaseAreCovered(){
        for(String label:new String[]{"agent","ai","magent","mattikagent:agent","MATTIKAGENT:AI","mattikagent:magent"}){
            assertTrue(InteractivePanelCommandGate.isPanelCommand("/"+label+"  WEBPANEL approve ABCxyz"));
        }
        assertFalse(InteractivePanelCommandGate.isPanelCommand("agent ask hello"));
        assertFalse(InteractivePanelCommandGate.isPanelCommand("music webpanel"));
    }
}
