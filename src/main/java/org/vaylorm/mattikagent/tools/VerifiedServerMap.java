package org.vaylorm.mattikagent.tools;

import org.vaylorm.mattikagent.security.SecurityManager;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Exists-only directory hints. No tree enumeration, content reads or authorization changes. */
public final class VerifiedServerMap {
    private VerifiedServerMap(){}
    public static final String OWNER_FILE="plugins/MattikAgent/project-context/server-map.yml";
    private static final int OWNER_BYTES=8192, OWNER_ENTRIES=12;
    private static final Map<String,List<String>> BUILTIN=Map.of(
            "skript",List.of("scripts"),
            "executableitems",List.of("items"),
            "denizen",List.of("scripts"),
            "executablecrafting",List.of("crafts","recipes"),
            "mythicmobs",List.of("Mobs","Skills","Items"));
    private static final Set<String> PRIVATE=Set.of("mattikagent","private","secret","secrets","credentials","credential",
            "token","tokens","password","passwords","auth","authentication","cache","caches","logs","log",
            "backup","backups","database","databases","db","data","userdata","playerdata","players","sessions","session",
            "project-context","world","worlds","config","configs","accounts","users","discordsrv","luckperms","authme","skinsrestorer","coreprotect");
    public record Entry(String path,String source){}
    public record Result(List<Entry> entries,int omitted){
        public Result{entries=List.copyOf(entries);}
        public String compact(int maxChars){
            int budget=Math.clamp(maxChars,0,700);
            String prefix="Verified gameplay dirs (existence only; not permission): ";
            if(budget<prefix.length()+20)return "";
            if(entries.isEmpty())return prefix+"none mapped.";
            StringBuilder b=new StringBuilder(prefix);
            int shown=0;
            for(Entry e:entries){
                String part=(shown==0?"":"; ")+e.path()+" ["+e.source()+"]";
                if(b.length()+part.length()+24>budget)break;
                b.append(part);shown++;
            }
            int more=omitted+entries.size()-shown;
            if(more>0)b.append(" (+").append(more).append(" omitted)");
            return b.toString();
        }
    }

    /** Owner-provided config is engine-managed and inaccessible to generic agent tools.
     * Return only literal path strings; never put free-text descriptions into the prompt. */
    static List<String> readOwnerPaths(Path root){
        try{
            Path abs=root.toAbsolutePath().normalize(),candidate=abs.resolve(OWNER_FILE);
            if(!Files.isRegularFile(candidate,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(candidate)
                    ||!candidate.toRealPath().equals(abs.toRealPath().resolve(OWNER_FILE))
                    ||Files.size(candidate)>OWNER_BYTES)return List.of();
            for(Path p=candidate.getParent();p!=null&&!p.equals(abs);p=p.getParent())
                if(Files.isSymbolicLink(p))return List.of();
            byte[] data;
            try(InputStream in=Files.newInputStream(candidate,LinkOption.NOFOLLOW_LINKS)){
                data=in.readNBytes(OWNER_BYTES+1);
            }
            if(data.length>OWNER_BYTES)return List.of();
            LoaderOptions opts=new LoaderOptions();opts.setAllowDuplicateKeys(false);opts.setMaxAliasesForCollections(0);
            opts.setNestingDepthLimit(8);opts.setCodePointLimit(OWNER_BYTES);
            Object parsed=new Yaml(new SafeConstructor(opts)).load(new String(data,StandardCharsets.UTF_8));
            if(!(parsed instanceof Map<?,?> m)||!(m.get("paths") instanceof List<?> paths))return List.of();
            return paths.stream().limit(OWNER_ENTRIES).filter(String.class::isInstance).map(String.class::cast).toList();
        }catch(IOException|RuntimeException invalid){return List.of();}
    }

    /** enabled data roots are supplied by Bukkit Plugin#getDataFolder, never by the model. */
    public static Result build(Path root,Map<String,Path> enabled,SecurityManager security,int maxEntries,boolean useOwner){
        if(root==null||security==null||enabled==null)return new Result(List.of(),0);
        Path abs=root.toAbsolutePath().normalize();int limit=Math.clamp(maxEntries,1,12);
        // Keep only enabled plugin data roots that are safe, relative and inside plugins/.
        LinkedHashMap<String,Path> roots=new LinkedHashMap<>();
        enabled.entrySet().stream().sorted(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER)).forEach(e->{
            Path p=e.getValue();if(p==null)return;
            Path folder=p.toAbsolutePath().normalize();
            if(!folder.startsWith(abs)||folder.equals(abs))return;
            String rel=normalize(abs.relativize(folder).toString());
            if(!valid(rel,2)||!directory(abs,rel,security))return;
            roots.putIfAbsent(e.getKey().toLowerCase(Locale.ROOT),folder);
        });
        LinkedHashMap<String,Entry> found=new LinkedHashMap<>();
        // Prefer explicit owner paths to keep server-specific routes visible when budget is small.
        if(useOwner)for(String input:readOwnerPaths(abs)){
            String relative=normalize(input);
            if(!valid(relative,3))continue;
            Path p=abs.resolve(relative).normalize();
            if(roots.values().stream().noneMatch(folder->p.startsWith(folder)&&!p.equals(folder)))continue;
            if(directory(abs,relative,security))found.putIfAbsent(relative,new Entry(relative,"owner"));
        }
        // Fixed candidates only: no Files.list, no directory counts or recursive walks.
        for(String name:List.of("skript","executableitems","denizen","executablecrafting","mythicmobs")){
            Path base=roots.get(name);if(base==null)continue;
            for(String leaf:BUILTIN.get(name)){
                String relative=normalize(abs.relativize(base.resolve(leaf)).toString());
                if(valid(relative,3)&&directory(abs,relative,security))found.putIfAbsent(relative,new Entry(relative,"detected"));
            }
        }
        List<Entry> all=new ArrayList<>(found.values());int take=Math.min(limit,all.size());
        return new Result(all.subList(0,take),all.size()-take);
    }
    private static String normalize(String s){return s==null?"":s.replace('\\','/').strip();}
    private static boolean valid(String relative,int minParts){
        if(relative.length()>128||relative.startsWith("/")||relative.endsWith("/"))return false;
        String[] parts=relative.split("/",-1);
        if(parts.length<minParts||parts.length>8||!parts[0].equalsIgnoreCase("plugins"))return false;
        for(String part:parts){
            if(!part.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,47}")||part.contains("..")
                    ||sensitive(part))return false;
        }
        return true;
    }
    private static boolean sensitive(String part){
        String lower=part.toLowerCase(Locale.ROOT);
        if(PRIVATE.contains(lower))return true;
        String compact=lower.replaceAll("[^a-z0-9]","");
        return List.of("secret","credential","password","private","apikey","accesstoken","userdata","playerdata","sessionhistory").stream().anyMatch(compact::contains);
    }
    private static boolean directory(Path root,String relative,SecurityManager security){
        try{
            Path allowed=security.validateAndResolvePath(relative).toPath().toAbsolutePath().normalize();
            return allowed.startsWith(root)&&Files.isDirectory(allowed,LinkOption.NOFOLLOW_LINKS)
                    &&!Files.isSymbolicLink(allowed);
        }catch(RuntimeException denied){return false;}
    }
}
