package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.security.SecurityManager;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ValidateArtifactToolTest {
    @TempDir Path root;
    private ValidateArtifactTool tool() {
        return new ValidateArtifactTool(new SecurityManager(root.toFile(),AgentConfig.fromMap(Map.of("security",
                Map.of("allowed_directories",List.of("plugins"),"forbidden_files",List.of("secret.yml"))))));
    }
    private JsonObject args(String path){ JsonObject a=new JsonObject(); a.addProperty("path",path); return a; }
    private Path file(String path,String content)throws Exception {
        Path p=root.resolve(path); Files.createDirectories(p.getParent()); Files.writeString(p,content); return p;
    }
    private JsonObject validate(String path,String text)throws Exception { file(path,text); return tool().execute(args(path)); }
    private void status(JsonObject result,String expected){
        assertEquals(expected,result.get("validation_status").getAsString(),result.toString());
        assertFalse(result.get("semantic_verified").getAsBoolean()); assertEquals("UNVERIFIED",result.get("runtime_status").getAsString());
    }
    @Test void yamlDuplicateAndMalformedDoNotLeakKeysOrValues()throws Exception {
        JsonObject duplicate=validate("plugins/check.yml","secret_key_name: first_secret\nsecret_key_name: other_secret\n");
        status(duplicate,"FAIL"); assertTrue(duplicate.get("success").getAsBoolean());
        assertTrue(duplicate.toString().contains("DUPLICATE_YAML_KEY")); assertTrue(duplicate.toString().contains("line"));
        assertFalse(duplicate.toString().contains("secret_key_name")); assertFalse(duplicate.toString().contains("first_secret"));
        JsonObject bad=validate("plugins/check.yml","credentials: [private_payload\n");
        status(bad,"FAIL"); assertFalse(bad.toString().contains("private_payload"));
    }
    @Test void strictJsonAndDuplicateKeys()throws Exception {
        status(validate("plugins/check.json","{\"a\":[1,true,null,{\"x\":\"secret\"}]}"),"PASS");
        JsonObject dup=validate("plugins/check.json","{\"confidential_token\":1,\"confidential_token\":2}");
        status(dup,"FAIL"); assertTrue(dup.toString().contains("DUPLICATE_JSON_KEY")); assertFalse(dup.toString().contains("confidential_token"));
        status(validate("plugins/check.json","{\"a\":2,}"),"FAIL");
        status(validate("plugins/check.json","// comment\n{\"a\":2}"),"FAIL");
    }
    @Test void realishEiStructureAndUnknownOptions()throws Exception {
        String fixture="""
                name: '&dItem'
                lore:
                - '&7a description'
                material: AMETHYST_SHARD
                disableStack: true
                unknown_future_feature: {whatever: true}
                activators:
                  activator1:
                    option: PLAYER_RIGHT_CLICK
                    detailedSlots:
                    - -1
                    playerCommands:
                    - minecraft:effect give %player% minecraft:night_vision 15 0 true
                    - 'title %player% actionbar {"text":"something"}'
                """;
        String p="plugins/ExecutableItems/items/Misc/test.yml";
        Path f=file(p,fixture); byte[] before=Files.readAllBytes(f);
        JsonObject ok=tool().execute(args(p)); status(ok,"PASS"); assertEquals("PASS",ok.get("structure_status").getAsString());
        assertArrayEquals(before,Files.readAllBytes(f)); assertTrue(ok.toString().contains("EI_LIMITED_STRUCTURE"));
        status(validate(p,"name: test\nactivators: [one,two]"),"FAIL");
        JsonObject bad=validate(p,"material: STONE\nactivators:\n  x:\n    playerCommands: [12]\n");
        status(bad,"FAIL"); assertTrue(bad.toString().contains("EI_COMMAND_SCALAR"));
        status(validate(p,"unknown_future_feature: true"),"PASS"); // absence of optional fields is not a fabricated schema error
    }
    @Test void denizenAndSkriptAreNotRuntimeVerified()throws Exception {
        JsonObject denizen=validate("plugins/Denizen/scripts/test.dsc","test:\n  type: task\n  script:\n  - narrate hello\n");
        status(denizen,"PASS"); assertTrue(denizen.toString().contains("DENIZEN_YAML_APPROXIMATION"));
        status(validate("plugins/Denizen/scripts/test.dsc","test: [invalid"),"UNSUPPORTED");
        JsonObject skript=validate("plugins/Skript/scripts/test.sk","on join:\n  broadcast \"test\"\n");
        status(skript,"UNSUPPORTED"); assertTrue(skript.toString().contains("RUNTIME_VALIDATION_REQUIRED"));
    }
    @Test void missingForbiddenProtectedAndVersionConflict()throws Exception {
        Files.createDirectories(root.resolve("plugins"));
        JsonObject missing=tool().execute(args("plugins/missing.yml")); status(missing,"UNSUPPORTED");
        assertFalse(missing.get("success").getAsBoolean());
        file("plugins/secret.yml","a: confidential");
        JsonObject forbidden=tool().execute(args("plugins/secret.yml")); status(forbidden,"UNSUPPORTED"); assertEquals("FORBIDDEN_PATH",forbidden.get("error_code").getAsString());
        file("plugins/MattikAgent/sessions.json","{}"); assertFalse(tool().execute(args("plugins/MattikAgent/sessions.json")).get("success").getAsBoolean());
        assertFalse(tool().execute(args("../outside.yml")).get("success").getAsBoolean());
        String p="plugins/test.yml"; JsonObject first=validate(p,"a: 1");
        file(p,"a: 2"); JsonObject a=args(p); a.addProperty("expected_version",first.get("version").getAsString());
        JsonObject stale=tool().execute(a); assertEquals("VERSION_CONFLICT",stale.get("error_code").getAsString()); status(stale,"UNSUPPORTED");
        assertNotEquals(first.get("version"),stale.get("version")); assertEquals("a: 2",Files.readString(root.resolve(p)));
    }
    @Test void boundsAndTags()throws Exception {
        JsonObject big=validate("plugins/test.yml","a: "+"x".repeat(1024*1024)); status(big,"UNSUPPORTED"); assertEquals("VALIDATION_LIMIT",big.get("error_code").getAsString());
        // The tag is never instantiated; no constructor or runtime behavior is claimed.
        JsonObject tag=validate("plugins/test.yml","a: !!java.lang.String x");
        assertFalse(tag.get("semantic_verified").getAsBoolean());
        JsonObject recursive=validate("plugins/test.yml","a: &foo [*foo]");
        status(recursive,"UNSUPPORTED");
    }
    @Test void syntaxGuardPreventsWriteEditBackupAndReload() throws Exception {
        String path="plugins/test.yml";
        Path f=file(path,"a: 1\n");
        var policy=new SecurityManager(root.toFile(),AgentConfig.fromMap(Map.of("security",
            Map.of("allowed_directories",List.of("plugins"),"forbidden_files",List.of()))));
        var backups=new org.vaylorm.mattikagent.security.BackupManager(root.toFile(),"backups/agent",true,java.util.logging.Logger.getAnonymousLogger());
        var called=new java.util.concurrent.atomic.AtomicInteger();
        org.vaylorm.mattikagent.tools.ServerCommandDispatcher dispatcher=command->{called.incrementAndGet();return "ok";};
        var write=new WriteConfigTool(policy,backups,dispatcher);
        var edit=new EditFileTool(policy,backups,dispatcher);
        JsonObject a=args(path); a.addProperty("content","a: [broken\n"); a.addProperty("reload_command","reload test");
        JsonObject fail=write.execute(a);
        assertEquals("INVALID_ARTIFACT_SYNTAX",fail.get("error_code").getAsString()); assertFalse(fail.get("write_committed").getAsBoolean()); assertFalse(fail.get("reload_executed").getAsBoolean());
        assertTrue(fail.getAsJsonObject("diagnostic").has("line"));
        JsonObject e=args(path); e.addProperty("old_text","a: 1"); e.addProperty("new_text","a: [broken"); e.addProperty("reload_command","reload test");
        assertEquals("INVALID_ARTIFACT_SYNTAX",edit.execute(e).get("error_code").getAsString());
        assertEquals("a: 1\n",Files.readString(f)); assertEquals(0,called.get());
        if(Files.exists(root.resolve("backups"))) try(var walk=Files.walk(root.resolve("backups"))) { assertEquals(0,walk.filter(Files::isRegularFile).count()); }
        a.addProperty("content","a: !custom_bukkit_tag value\n"); assertTrue(write.execute(a).get("write_committed").getAsBoolean());
        assertEquals(1,called.get()); assertEquals("a: !custom_bukkit_tag value\n",Files.readString(f));
        assertNull(ValidateArtifactTool.prospectiveSyntaxError(Path.of("file.sk"), "bad: [".getBytes()));
        assertNull(ValidateArtifactTool.prospectiveSyntaxError(Path.of("file.dsc"), "bad: [".getBytes()));
    }
}