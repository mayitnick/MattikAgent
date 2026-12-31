package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConfigReloadEvidenceTest {
    private static JsonObject obj(Object... fields){
        JsonObject o=new JsonObject();for(int i=0;i<fields.length;i+=2){String key=(String)fields[i];Object v=fields[i+1];if(v instanceof Boolean b)o.addProperty(key,b);else o.addProperty(key,v.toString());}return o;
    }
    @Test void legacyGenericBukkitReloadIsNotGameplayEvidence(){
        ReActProgressGuard guard=new ReActProgressGuard();
        guard.record("plugin_control",obj("action","reload","plugin_name","ExecutableItems"),obj("success",true,"message","Bukkit reloadConfig()"),true);
        assertFalse(guard.checkCompletion("ExecutableItems reloaded.").supported());
    }
    @Test void explicitConfigOnlyReceiptSupportsOnlyNarrowClaim(){
        ReActProgressGuard guard=new ReActProgressGuard();
        guard.record("plugin_control",obj("action","reload_config","plugin_name","ExecutableItems"),
                obj("success",true,"config_reload_executed",true,"reload_verified",false),true);
        assertTrue(guard.checkCompletion("Configuration reloaded.").supported());
        assertFalse(guard.checkCompletion("ExecutableItems reloaded.").supported());
        assertFalse(guard.checkCompletion("Configuration reloaded. ExecutableItems reloaded.").supported());
    }
    @Test void trueTypedArtifactReloadStillSupportsReport(){
        ReActProgressGuard guard=new ReActProgressGuard();
        guard.record("execute_command",obj("command","ei reload"),
                obj("success",true,"reload_verified",true,"verification_status","EXECUTABLEITEMS_RELOAD_REPORTED","reload_receipt","Successfully reloaded"),true);
        assertTrue(guard.checkCompletion("ExecutableItems reloaded.").supported());
    }
}
