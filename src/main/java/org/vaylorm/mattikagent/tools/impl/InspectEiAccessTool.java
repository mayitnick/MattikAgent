package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.plugin.Plugin;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.PaperMainThreadExecutor;
import org.vaylorm.mattikagent.tools.PluginGrounding;

/** Only an exact EI use node and optional explicitly named online subject. Never grants permissions or probes offline players. */
public final class InspectEiAccessTool implements AgentTool {
    record Observation(PluginGrounding.State ei,PluginGrounding.State luckPerms,
                       String registeredDefault,Boolean nonOpDefault,Boolean online,Boolean op,Boolean actual){}
    @FunctionalInterface interface Lookup {Observation observe(String node,String player)throws Exception;}
    private final Lookup lookup;
    public InspectEiAccessTool(Plugin plugin){
        this((node,player)->PaperMainThreadExecutor.call(plugin,()->observeBukkit(node,player)));
    }
    InspectEiAccessTool(Lookup lookup){this.lookup=lookup;}
    @Override public String getName(){return "inspect_ei_access";}
    @Override public String getDescription(){
        return "Read-only exact EI item-use permission ei.item.<id>, registered Bukkit default, LuckPerms availability, and optional explicitly named online player's actual hasPermission/isOp. Offline/unknown stays unknown. No grants, no gameplay test.";
    }
    @Override public JsonObject getParametersSchema(){
        JsonObject s=new JsonObject(),p=new JsonObject(),id=new JsonObject(),player=new JsonObject();
        s.addProperty("type","object");s.addProperty("additionalProperties",false);
        id.addProperty("type","string");id.addProperty("description","Actual exact EI item ID (no wildcard or file path)");
        player.addProperty("type","string");player.addProperty("description","Optional exact online player name relevant to authorized test, no discovery");
        p.add("item_id",id);p.add("player",player);s.add("properties",p);
        var required=new com.google.gson.JsonArray();required.add("item_id");s.add("required",required);return s;
    }
    @Override public JsonObject execute(JsonObject args){
        String id=str(args,"item_id"),player=str(args,"player");
        if(args==null||args.keySet().stream().anyMatch(k->!k.equals("item_id")&&!k.equals("player"))
                ||!id.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,95}")||id.contains("..")
                ||args.has("player")&&!player.matches("[A-Za-z0-9_]{1,16}")){
            return error("INVALID_ARGUMENTS","Supply exact EI item ID and optional exact online player name.");
        }
        String node="ei.item."+id;
        try{
            Observation obs=lookup.observe(node,player);
            JsonObject out=new JsonObject();out.addProperty("success",true);out.addProperty("item_id",id);out.addProperty("permission_node",node);
            out.addProperty("executableitems",obs.ei().name());out.addProperty("luckperms",obs.luckPerms().name());
            out.addProperty("registered_default",obs.registeredDefault()==null?"UNKNOWN":obs.registeredDefault());
            if(obs.nonOpDefault()!=null)out.addProperty("registered_default_non_op",obs.nonOpDefault());
            if(!player.isBlank()){
                out.addProperty("player",player);
                if(obs.online()!=null)out.addProperty("online",obs.online());
                if(Boolean.TRUE.equals(obs.online())){
                    if(obs.op()!=null)out.addProperty("player_is_op",obs.op());
                    if(obs.actual()!=null)out.addProperty("has_permission",obs.actual());
                }else out.addProperty("player_permission_status","UNKNOWN_OFFLINE_OR_NOT_FOUND");
            }
            out.addProperty("note","A registered default is not an authoritative permission check for every player; plugins or attachments may override it. The optional online player's has_permission is only that player's current node result, not proof that this item exists or works in game.");
            return out;
        }catch(Exception e){return error("ACCESS_LOOKUP_UNAVAILABLE","Could not read the current Bukkit permission state; no access verdict inferred.");}
    }
    private static Observation observeBukkit(String node,String name){
        Permission permission=Bukkit.getPluginManager().getPermission(node);
        String registered=permission==null?null:permission.getDefault().name();
        Boolean nonOp=permission==null?null:permission.getDefault().getValue(false);
        Player p=name.isBlank()?null:Bukkit.getPlayerExact(name);
        boolean online=p!=null&&p.isOnline()&&p.getName().equalsIgnoreCase(name);
        return new Observation(PluginGrounding.bukkitState("ExecutableItems"),PluginGrounding.bukkitState("LuckPerms"),
                registered,nonOp,name.isBlank()?null:online,online?p.isOp():null,online?p.hasPermission(node):null);
    }
    private static String str(JsonObject args,String key){
        if(args==null)return "";var v=args.get(key);
        return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isString()?v.getAsString().trim():"";
    }
    private static JsonObject error(String code,String msg){
        JsonObject out=new JsonObject();out.addProperty("success",false);out.addProperty("error_code",code);out.addProperty("error",msg);return out;
    }
}
