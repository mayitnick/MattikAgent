package org.vaylorm.mattikagent.tools;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import java.io.File;
import java.nio.file.Path;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.security.SecurityManager;
import java.util.*;
import java.util.function.Function;

/** Bounded, read-only snapshot of known plugin command families. Never probes arbitrary commands. */
public final class PluginGrounding {
    private PluginGrounding(){}
    public enum State { ENABLED, DISABLED, ABSENT, UNKNOWN }
    public record Block(String plugin,String code,String guidance){}
    private record Family(String plugin,String representative,Set<String> roots){}
    private static final List<Family> KNOWN=List.of(
            new Family("ExecutableItems","ei",Set.of("ei","executableitems","executableitems:ei","executableitems:executableitems")),
            new Family("Skript","sk",Set.of("sk","skript","skript:sk","skript:skript")),
            new Family("Denizen","denizen",Set.of("denizen","denizen:denizen")),
            new Family("LuckPerms","lp",Set.of("lp","luckperms","luckperms:lp","luckperms:luckperms")));
    public static String knownPlugin(String command){
        if(command==null)return "";
        String clean=command.strip();if(clean.startsWith("/"))clean=clean.substring(1).strip();
        String root=clean.split("\\s+",2)[0].toLowerCase(Locale.ROOT);
        return KNOWN.stream().filter(f->f.roots().contains(root)).map(Family::plugin).findFirst().orElse("");
    }
    public static Block check(String command,Function<String,State> lookup){
        String plugin=knownPlugin(command);if(plugin.isBlank())return null;
        State state=lookup.apply(plugin);
        if(state==State.ABSENT||state==State.DISABLED){
            String guidance=plugin.equals("LuckPerms")
                    ?"LuckPerms commands are not available. For EI item access use inspect_ei_access with its actual item ID; inspect existing permissions/configuration only as needed. Do not invent a permission provider or grant OP/wildcards."
                    :"This plugin's commands are unavailable. Use plugin_control list to see installed alternatives, or report the missing/disabled prerequisite. Do not install or enable plugins unless explicitly authorized.";
            return new Block(plugin,state==State.ABSENT?"PLUGIN_NOT_INSTALLED":"PLUGIN_DISABLED",guidance);
        }
        // Unknown does not prove absence; ordinary/custom command dispatch is unchanged.
        return null;
    }
    /** Call on Bukkit main thread. The known names are fixed, not model input. */
    public static State bukkitState(String plugin){
        Plugin p=Bukkit.getPluginManager().getPlugin(plugin);
        if(p==null){
            for(Plugin candidate:Bukkit.getPluginManager().getPlugins()){
                if(candidate.getName().equalsIgnoreCase(plugin)){p=candidate;break;}
            }
        }
        return p==null?State.ABSENT:p.isEnabled()?State.ENABLED:State.DISABLED;
    }
    static String format(List<String> enabled,Function<String,State> lookup,Function<String,Boolean> registered){
        return format(enabled,lookup,registered,700);
    }
    private static String format(List<String> enabled,Function<String,State> lookup,Function<String,Boolean> registered,int nameBudget){
        StringBuilder b=new StringBuilder("Server plugin snapshot (current at task start; no inferred permissions): ");
        List<String> names=enabled.stream().filter(Objects::nonNull).filter(n->n.matches("[A-Za-z0-9._-]{1,48}"))
                .distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        b.append("enabled: ");
        int included=0;
        for(String name:names){
            if(included==32||b.length()+name.length()+2>nameBudget)break;
            if(included>0)b.append(", ");b.append(name);included++;
        }
        if(included==0)b.append("(none listed)");
        if(names.size()>included)b.append(" (+").append(names.size()-included).append(" omitted)");
        b.append(". Known command roots: ");
        for(Family f:KNOWN){
            State state=lookup.apply(f.plugin());if(state==null)state=State.UNKNOWN;
            b.append(f.representative()).append('=').append(state.name());
            if(state==State.ENABLED)b.append(Boolean.TRUE.equals(registered.apply(f.representative()))?"/registered Bukkit command":"/registration unconfirmed");
            b.append("; ");
        }
        return b.toString();
    }
    /** Call on main thread. Listing plugin names is not a proof of command or mechanics success. */
    public static String snapshot(File serverRoot,SecurityManager security,AgentConfig cfg){
        List<Plugin> enabled=Arrays.stream(Bukkit.getPluginManager().getPlugins()).filter(Plugin::isEnabled).toList();
        List<String> names=enabled.stream().map(Plugin::getName).toList();
        boolean mapEnabled=cfg!=null&&cfg.isServerMapEnabled();
        String base=format(names,PluginGrounding::bukkitState,root->{
            var cmd=Bukkit.getPluginCommand(root);
            return cmd!=null&&cmd.getPlugin().isEnabled()&&cmd.getPlugin().getName().equalsIgnoreCase(knownPlugin(root));
        },mapEnabled?450:700);
        if(!mapEnabled||serverRoot==null)return base;
        Map<String,Path> roots=new LinkedHashMap<>();
        for(Plugin p:enabled)roots.put(p.getName(),p.getDataFolder().toPath());
        var map=VerifiedServerMap.build(serverRoot.toPath(),roots,security,cfg.getServerMapMaxEntries(),cfg.isServerMapOwnerEnabled());
        return combine(base,map,cfg.getServerMapMaxChars());
    }
    static String combine(String base,VerifiedServerMap.Result map,int maxChars){
        String dirs=map.compact(Math.min(maxChars,1400-base.length()-1));
        return dirs.isBlank()?base:base+"\n"+dirs;
    }
}
