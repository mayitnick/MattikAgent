package org.vaylorm.mattikagent.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.security.SecurityManager;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedServerMapTest {
    @TempDir Path root;
    Path dir(String name)throws Exception{return Files.createDirectories(root.resolve(name));}
    SecurityManager security(List<String> permitted){
        return new SecurityManager(root.toFile(),AgentConfig.fromMap(Map.of("security",Map.of("allowed_directories",permitted))));
    }
    void owner(String body)throws Exception{
        Path file=root.resolve(VerifiedServerMap.OWNER_FILE);Files.createDirectories(file.getParent());Files.writeString(file,body);
    }
    @Test void onlyExistingEnabledSafeDirectoriesWithOwnerProvenanceAndNoFileScan()throws Exception{
        Path ei=dir("plugins/ExecutableItems"),skript=dir("plugins/Skript"),ec=dir("plugins/ExecutableCrafting");
        Path custom=dir("plugins/CustomGameplay");
        dir("plugins/ExecutableItems/items");
        dir("plugins/ExecutableItems/private");
        dir("plugins/Skript/scripts");
        dir("plugins/ExecutableCrafting/recipes");
        dir("plugins/CustomGameplay/special");
        dir("plugins/CustomGameplay/private");
        dir("plugins/CustomGameplay/private-data");
        dir("plugins/Denizen/scripts"); // not in enabled map
        Files.writeString(root.resolve("plugins/Skript/scripts/private-secret.sk"),"DO_NOT_READ_THIS_FILE");
        owner("""
                paths:
                  - plugins/CustomGameplay/special
                  - plugins/CustomGameplay/private
                  - plugins/CustomGameplay/private-data
                  - plugins/Denizen/scripts
                  - plugins/ExecutableItems/items
                  - plugins/ExecutableItems/missing
                  - plugins/Skript/scripts/private-secret.sk
                  - plugins/../plugins/Skript/scripts
                  - ../outside
                  - plugins/MattikAgent/project-context
                """);
        SecurityManager sec=security(List.of("plugins"));
        var result=VerifiedServerMap.build(root,Map.of("ExecutableItems",ei,"Skript",skript,"ExecutableCrafting",ec,"CustomGameplay",custom),sec,8,true);
        assertEquals(List.of(
                new VerifiedServerMap.Entry("plugins/CustomGameplay/special","owner"),
                new VerifiedServerMap.Entry("plugins/ExecutableItems/items","owner"),
                new VerifiedServerMap.Entry("plugins/Skript/scripts","detected"),
                new VerifiedServerMap.Entry("plugins/ExecutableCrafting/recipes","detected")),result.entries());
        String text=result.compact(550);
        assertTrue(text.contains("[owner]"));assertTrue(text.contains("[detected]"));
        assertFalse(text.contains("private"));assertFalse(text.contains("DO_NOT_READ"));assertFalse(text.contains("Denizen"));
        assertThrows(SecurityException.class,()->sec.validateAndResolvePath(VerifiedServerMap.OWNER_FILE));
        assertThrows(SecurityException.class,()->sec.validateAndResolveMutationPath(VerifiedServerMap.OWNER_FILE));
    }
    @Test void refreshAndLimitsAndPermissionPolicy()throws Exception{
        Path ei=dir("plugins/ExecutableItems"),skript=dir("plugins/Skript");
        dir("plugins/ExecutableItems/items");dir("plugins/Skript/scripts");
        var enabled=Map.of("ExecutableItems",ei,"Skript",skript);
        var restricted=VerifiedServerMap.build(root,enabled,security(List.of("plugins/ExecutableItems")),8,true);
        assertEquals(List.of(new VerifiedServerMap.Entry("plugins/ExecutableItems/items","detected")),restricted.entries());
        var capped=VerifiedServerMap.build(root,enabled,security(List.of("plugins")),1,false);
        assertEquals(1,capped.entries().size());assertEquals(1,capped.omitted());
        String merged=PluginGrounding.combine("A".repeat(1150),capped,550);
        assertTrue(merged.length()<=1400);assertTrue(merged.contains("Verified gameplay dirs"));
        Files.delete(root.resolve("plugins/ExecutableItems/items"));
        var refreshed=VerifiedServerMap.build(root,enabled,security(List.of("plugins")),8,false);
        assertEquals(List.of(new VerifiedServerMap.Entry("plugins/Skript/scripts","detected")),refreshed.entries());
        assertTrue(refreshed.compact(100).length()<=100);
    }
    @Test void ownerFileIsBoundedAndRejectedIfMalformedOrSymlinked()throws Exception{
        Path custom=dir("plugins/Custom");dir("plugins/Custom/gameplay");
        owner("paths: [plugins/Custom/gameplay]\n"+"x".repeat(9000));
        assertTrue(VerifiedServerMap.readOwnerPaths(root).isEmpty());
        owner("paths: [plugins/Custom/gameplay]\npaths: [plugins/Custom/other]\n");
        assertTrue(VerifiedServerMap.readOwnerPaths(root).isEmpty());
        owner("paths: [plugins/Custom/gameplay]\n");
        assertEquals(1,VerifiedServerMap.readOwnerPaths(root).size());
        var noOwner=VerifiedServerMap.build(root,Map.of("Custom",custom),security(List.of("plugins")),8,false);
        assertTrue(noOwner.entries().isEmpty());
        // Symlink test conditional on platform privilege. SecurityManager rejects either symlink or junction.
        Path link=root.resolve("plugins/Custom/link"),outside=dir("outside");
        try{
            Files.createSymbolicLink(link,outside);
            owner("paths: [plugins/Custom/link]\n");
            assertTrue(VerifiedServerMap.build(root,Map.of("Custom",custom),security(List.of("plugins")),8,true).entries().isEmpty());
        }catch(UnsupportedOperationException|java.io.IOException denied){}
    }
    @Test void configurationDefaultsAndBounds(){
        var defaults=AgentConfig.fromMap(Map.of());assertTrue(defaults.isServerMapEnabled());assertEquals(8,defaults.getServerMapMaxEntries());
        var cfg=AgentConfig.fromMap(Map.of("agent",Map.of("server_map",Map.of("enabled",false,"include_owner_paths",false,"max_entries",1000,"max_chars",-1))));
        assertFalse(cfg.isServerMapEnabled());assertFalse(cfg.isServerMapOwnerEnabled());assertEquals(12,cfg.getServerMapMaxEntries());assertEquals(100,cfg.getServerMapMaxChars());
    }
}
