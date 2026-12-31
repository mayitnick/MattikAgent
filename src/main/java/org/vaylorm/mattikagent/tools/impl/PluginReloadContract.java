package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import java.util.Locale;

/** Bukkit reloadConfig() reads plugin configuration only, not a gameplay artifact. */
final class PluginReloadContract {
    private PluginReloadContract(){}
    static String artifactCommand(String plugin){
        if(plugin==null)return "";
        return switch(plugin.strip().toLowerCase(Locale.ROOT)){
            case "executableitems","ei" -> "ei reload";
            case "skript","sk" -> "sk reload <script-name>";
            case "denizen" -> "denizen reload scripts";
            default -> "";
        };
    }
    static JsonObject ambiguousArtifactReload(String plugin){
        String command=artifactCommand(plugin);
        if(command.isBlank())return null;
        JsonObject out=new JsonObject();out.addProperty("success",false);out.addProperty("reload_executed",false);
        out.addProperty("reload_verified",false);out.addProperty("reload_status","NOT_EXECUTED");
        out.addProperty("error_code","ARTIFACT_RELOAD_REQUIRED");out.addProperty("recommended_tool","execute_command");
        out.addProperty("recommended_command",command);
        out.addProperty("error","Generic Bukkit reloadConfig() does not load gameplay files. After validating the exact changed revision, call execute_command with the documented command. Use reload_config only if the administrator explicitly wants the plugin's config.yml reloaded.");
        return out;
    }
    static JsonObject configOnly(String plugin){
        JsonObject out=new JsonObject();out.addProperty("success",true);out.addProperty("plugin_name",plugin);
        out.addProperty("action","reload_config");out.addProperty("config_reload_executed",true);
        out.addProperty("reload_verified",false);out.addProperty("reload_status","CONFIG_ONLY");
        String cmd=artifactCommand(plugin);
        if(!cmd.isBlank()){out.addProperty("recommended_tool","execute_command");out.addProperty("recommended_command",cmd);}
        out.addProperty("message","Bukkit reloadConfig() returned for the plugin configuration only; gameplay files/items/scripts were not verified or loaded by this tool.");
        return out;
    }
    static JsonObject rconUnavailable(String plugin){
        JsonObject out=ambiguousArtifactReload(plugin);
        if(out!=null)return out;
        out=new JsonObject();out.addProperty("success",false);out.addProperty("reload_executed",false);
        out.addProperty("reload_verified",false);out.addProperty("reload_status","NOT_EXECUTED");
        out.addProperty("error_code","CONFIG_RELOAD_UNAVAILABLE_OVER_RCON");
        out.addProperty("error","Bukkit reloadConfig is not callable over RCON. Use a documented plugin-specific command with execute_command; never guess plugman or restart.");
        return out;
    }
}
