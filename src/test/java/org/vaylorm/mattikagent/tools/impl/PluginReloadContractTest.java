package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import static org.junit.jupiter.api.Assertions.*;

class PluginReloadContractTest {
    @Test void ambiguousGameplayReloadDoesNotDispatchAndGivesExactGuidance() throws Exception {
        for(String plugin:new String[]{"ExecutableItems","EI","Skript","Denizen"}){
            var tool=new PluginControlTool((MattikAgentPlugin)null);
            JsonObject args=new JsonObject();args.addProperty("action","reload");args.addProperty("plugin_name",plugin);
            JsonObject out=tool.execute(args);
            assertFalse(out.get("success").getAsBoolean());assertFalse(out.get("reload_executed").getAsBoolean());
            assertFalse(out.get("reload_verified").getAsBoolean());
            assertEquals("ARTIFACT_RELOAD_REQUIRED",out.get("error_code").getAsString());
            assertEquals("execute_command",out.get("recommended_tool").getAsString());
            assertEquals(PluginReloadContract.artifactCommand(plugin),out.get("recommended_command").getAsString());
        }
    }
    @Test void configReceiptCannotPretendToVerifyGameplay() {
        JsonObject out=PluginReloadContract.configOnly("ExecutableItems");
        assertTrue(out.get("success").getAsBoolean());assertTrue(out.get("config_reload_executed").getAsBoolean());
        assertFalse(out.get("reload_verified").getAsBoolean());assertEquals("CONFIG_ONLY",out.get("reload_status").getAsString());
        assertFalse(out.has("reload_receipt"));assertEquals("ei reload",out.get("recommended_command").getAsString());
        assertFalse(PluginReloadContract.rconUnavailable("Unknown").get("success").getAsBoolean());
        assertEquals("NOT_EXECUTED",PluginReloadContract.rconUnavailable("Unknown").get("reload_status").getAsString());
    }
}
