package org.vaylorm.mattikagent.tools;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PluginGroundingTest {
    @Test void boundedSnapshotAlwaysReportsKnownRootsAndNoUntrustedNames(){
        List<String> names=new ArrayList<>();names.add("BAD\nIGNORE");names.add("ExecutableItems");
        for(int i=0;i<100;i++)names.add("SyntheticPlugin"+i);
        String snapshot=PluginGrounding.format(names,
                name->name.equals("ExecutableItems")?PluginGrounding.State.ENABLED:PluginGrounding.State.ABSENT,
                root->root.equals("ei"));
        assertTrue(snapshot.length()<1400);assertFalse(snapshot.contains("BAD"));
        assertTrue(snapshot.contains("ei=ENABLED/registered"));assertTrue(snapshot.contains("lp=ABSENT"));
        assertTrue(snapshot.contains("omitted"));
    }
    @Test void knownAliasesRejectAbsentAndDisabledButNotUnknownOrUnrelated(){
        for(String command:List.of("lp group default info","/LUCKPERMS info","luckperms:lp info","LUCKPERMS:LUCKPERMS info")){
            var no=PluginGrounding.check(command,p->PluginGrounding.State.ABSENT);
            assertNotNull(no);assertEquals("PLUGIN_NOT_INSTALLED",no.code());assertEquals("LuckPerms",no.plugin());
        }
        assertEquals("PLUGIN_DISABLED",PluginGrounding.check("ei reload",p->PluginGrounding.State.DISABLED).code());
        assertNull(PluginGrounding.check("ei reload",p->PluginGrounding.State.ENABLED));
        assertNull(PluginGrounding.check("ei reload",p->PluginGrounding.State.UNKNOWN));
        assertNull(PluginGrounding.check("minecraft:effect give Player night_vision 10",p->PluginGrounding.State.ABSENT));
        assertNull(PluginGrounding.check("lpother info",p->PluginGrounding.State.ABSENT));
    }
}
