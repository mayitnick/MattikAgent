package org.vaylorm.mattikagent.jarinspection;

import com.google.gson.*;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.zip.*;

/** Narrow local inspection; no archive extraction, class loading, arbitrary paths or raw resource reads. */
public final class JarInspectionTools {
    private static final long MAX_JAR = 128L * 1024 * 1024;
    private static final int MAX_CLASS = 2 * 1024 * 1024;
    private static final int MAX_ENTRIES = 60000, MAX_FILES = 2048, PAGE_BYTES = 5000;
    private JarInspectionTools() {}

    public static void register(ToolRegistry registry, File serverRoot) {
        register(registry, serverRoot, () -> true);
    }
    public static void register(ToolRegistry registry, File serverRoot, BooleanSupplier enabled) {
        for (String name : List.of("list_plugin_jars", "list_jar_classes", "inspect_jar_class"))
            registry.register(new Inspection(name, serverRoot.toPath().toAbsolutePath().normalize(), enabled));
    }

    private record Inspection(String name, Path root, BooleanSupplier enabled) implements AgentTool {
        @Override public String getName() { return name; }
        @Override public String getDescription() {
            return switch(name) {
                case "list_plugin_jars" -> "List direct installed plugins/*.jar filenames and sizes. Read-only, paginated.";
                case "list_jar_classes" -> "Search class binary names in an exact installed plugin jar (case-insensitive substring). No resources.";
                default -> "Inspect an exact installed plugin class. Section members lists signatures/descriptors; references lists constant-pool refs (not proof of a call); calls lists actual JVM invoke sites, caller and bytecode offset. No execution, strings, or resource contents.";
            };
        }
        @Override public JsonObject getParametersSchema() {
            JsonObject props = new JsonObject(), schema = new JsonObject();
            JsonArray required = new JsonArray();
            if (!name.equals("list_plugin_jars")) { props.add("jar", prop("string", "Exact filename from list_plugin_jars")); required.add("jar"); }
            if (name.equals("inspect_jar_class")) {
                props.add("class_name", prop("string", "Exact fully qualified binary class name (including $ for nested classes)"));
                required.add("class_name");
                JsonObject section = prop("string", "members (default), references, or calls");
                JsonArray values = new JsonArray(); for(String v : List.of("members","references","calls")) values.add(v);
                section.add("enum", values); props.add("section", section);
            }
            props.add("query", prop("string", "Optional case-insensitive literal search/filter"));
            props.add("offset", prop("integer", "Start index in filtered results, default 0"));
            props.add("limit", prop("integer", "Maximum rows, 1-50, default 30; page may be shorter"));
            schema.addProperty("type", "object"); schema.add("properties", props); schema.add("required", required);
            schema.addProperty("additionalProperties", false); return schema;
        }
        @Override public JsonObject execute(JsonObject args) {
            if (!enabled.getAsBoolean()) return fail("disabled");
            try {
                for (String key : args.keySet())
                    if (!getParametersSchema().getAsJsonObject("properties").has(key)) throw new Rejection("invalid_argument");
                String query = optionalString(args,"query","",160).toLowerCase(Locale.ROOT);
                int offset = number(args,"offset",0,0,100000), limit = number(args,"limit",30,1,50);
                Path dir = pluginDirectory(root);
                List<Path> paths = candidates(dir);
                if (name.equals("list_plugin_jars")) {
                    List<JsonObject> rows = new ArrayList<>();
                    for (Path p : paths) {
                        String file = p.getFileName().toString();
                        if (!file.toLowerCase(Locale.ROOT).contains(query)) continue;
                        BasicFileAttributes a = safeFile(p);
                        JsonObject row = new JsonObject(); row.addProperty("jar",file); row.addProperty("bytes",a.size());
                        row.addProperty("inspectable", a.size() <= MAX_JAR && a.size() > 0); rows.add(row);
                    }
                    return page(new JsonObject(),rows,offset,limit,"jars");
                }
                String jar = optionalString(args,"jar","",180);
                if (!validJarName(jar)) throw new Rejection("invalid_jar");
                Path path = paths.stream().filter(p -> p.getFileName().toString().equals(jar)).findFirst().orElseThrow(() -> new Rejection("jar_not_found"));
                BasicFileAttributes before = safeFile(path);
                if (before.size() <= 0 || before.size() > MAX_JAR) throw new Rejection("jar_size_limit");
                JsonObject result = new JsonObject(); result.addProperty("jar",jar);
                try (ZipFile zip = new ZipFile(path.toFile())) {
                    if (zip.size() > MAX_ENTRIES) throw new Rejection("jar_entry_limit");
                    if (name.equals("list_jar_classes")) {
                        Set<String> classes = new TreeSet<>();
                        Enumeration<? extends ZipEntry> entries = zip.entries();
                        while (entries.hasMoreElements()) {
                            ZipEntry entry = entries.nextElement();
                            String pathName = entry.getName();
                            if (entry.isDirectory() || !pathName.endsWith(".class")) continue;
                            String internal = pathName.substring(0,pathName.length()-6);
                            if (internal.startsWith("META-INF/") || !JarClassReader.validInternalName(internal)) continue;
                            String binary = internal.replace('/','.');
                            if (binary.toLowerCase(Locale.ROOT).contains(query)) classes.add(binary);
                        }
                        List<JsonObject> rows = new ArrayList<>(); for (String binary : classes) {
                            JsonObject row = new JsonObject(); row.addProperty("class_name",binary); rows.add(row);
                        }
                        result = page(result, rows, offset, limit, "classes");
                    } else {
                        String binary = optionalString(args,"class_name","",240);
                        if (!JarClassReader.validBinaryName(binary)) throw new Rejection("invalid_class_name");
                        String section = optionalString(args,"section","members",30);
                        if (!Set.of("members","references","calls").contains(section)) throw new Rejection("invalid_section");
                        byte[] bytes = readClass(zip,binary);
                        JarClassReader.Result parsed = JarClassReader.parse(bytes,section);
                        if (!binary.equals(parsed.metadata().get("class").getAsString())) throw new Rejection("class_name_mismatch");
                        // Large interface lists can exceed output budget; include only bounded first 8 and total.
                        JsonArray interfaces = parsed.metadata().getAsJsonArray("interfaces");
                        while (interfaces.size() > 8) interfaces.remove(interfaces.size()-1);
                        result.add("metadata",parsed.metadata());
                        result.addProperty("section",section);
                        result.addProperty("source_truncated",parsed.inputTruncated());
                        result.addProperty("interpretation",switch(section) {
                            case "references" -> "Constant-pool symbols only, not necessarily actual bytecode usage.";
                            case "calls" -> "Static invoke instruction sites; no reachability or dynamic target resolution.";
                            default -> "JVM descriptors, numeric access flags, optional generic signatures.";
                        });
                        List<JsonObject> rows = parsed.rows().stream().filter(r -> r.toString().toLowerCase(Locale.ROOT).contains(query)).toList();
                        result = page(result, rows, offset, limit, "rows");
                    }
                }
                BasicFileAttributes after = safeFile(path);
                if (before.size()!=after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                        || !Objects.equals(before.fileKey(),after.fileKey())) throw new Rejection("jar_changed");
                return result;
            } catch (Rejection e) { return fail(e.getMessage()); }
            catch (IOException | RuntimeException e) { return fail("malformed_or_unavailable"); }
        }
    }

    private static JsonObject prop(String type,String desc) {
        JsonObject p = new JsonObject(); p.addProperty("type",type); p.addProperty("description",desc); return p;
    }
    private static String optionalString(JsonObject args,String key,String fallback,int max) throws Rejection {
        if (!args.has(key)) return fallback;
        JsonElement value = args.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new Rejection("invalid_argument");
        String str = value.getAsString(); if (str.length() > max || str.chars().anyMatch(Character::isISOControl)) throw new Rejection("invalid_argument");
        return str;
    }
    private static int number(JsonObject args,String key,int fallback,int min,int max) throws Rejection {
        if (!args.has(key)) return fallback;
        JsonElement e = args.get(key);
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw new Rejection("invalid_argument");
        try {
            int value=e.getAsBigDecimal().intValueExact();
            if(value<min||value>max) throw new Rejection("invalid_argument"); return value;
        } catch (ArithmeticException ex) { throw new Rejection("invalid_argument"); }
    }
    private static Path pluginDirectory(Path root) throws IOException {
        Path realRoot = root.toRealPath(), dir = realRoot.resolve("plugins");
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dir) || !dir.toRealPath().equals(dir))
            throw new Rejection("plugins_directory_unavailable");
        return dir;
    }
    private static boolean validJarName(String n) {
        return n.length() <= 180 && !n.contains("..") && n.matches("[\\p{L}\\p{N}_ .()+$-]{1,175}\\.jar");
    }
    private static BasicFileAttributes safeFile(Path path) throws IOException {
        BasicFileAttributes a = Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile() || Files.isSymbolicLink(path) || !path.toRealPath().equals(path)) throw new Rejection("unsafe_jar");
        return a;
    }
    private static List<Path> candidates(Path dir) throws IOException {
        List<Path> result = new ArrayList<>(); int count=0;
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir)) {
            for(Path p:stream) {
                if(++count>MAX_FILES) throw new Rejection("plugins_directory_limit");
                if(!validJarName(p.getFileName().toString())) continue;
                try { safeFile(p); result.add(p); }
                catch(IOException ignored) { /* unavailable or link: never follow */ }
            }
        }
        result.sort(Comparator.comparing(p->p.getFileName().toString())); return result;
    }
    private static byte[] readClass(ZipFile zip,String binary) throws IOException {
        String entryName=binary.replace('.','/')+".class";
        ZipEntry found=null; Enumeration<? extends ZipEntry> entries=zip.entries();
        while(entries.hasMoreElements()) {
            ZipEntry e=entries.nextElement();
            if(e.getName().equals(entryName)) {
                if(found!=null) throw new Rejection("duplicate_class_entry"); found=e;
            }
        }
        if(found==null || found.isDirectory()) throw new Rejection("class_not_found");
        long size=found.getSize(), compressed=found.getCompressedSize();
        if(size<=0||size>MAX_CLASS||compressed<=0||size>compressed*500L) throw new Rejection("class_size_limit");
        byte[] bytes;
        try(InputStream input=zip.getInputStream(found)) { bytes=input.readNBytes(MAX_CLASS+1); }
        CRC32 crc=new CRC32(); crc.update(bytes);
        if(bytes.length!=size||crc.getValue()!=found.getCrc()) throw new Rejection("invalid_class_entry");
        return bytes;
    }
    private static JsonObject page(JsonObject r,List<JsonObject> rows,int offset,int limit,String key) {
        r.addProperty("success",true); r.addProperty("total_found",rows.size()); r.addProperty("offset",offset);
        JsonArray out=new JsonArray(); r.add(key,out); int index=Math.min(offset,rows.size());
        while(index<rows.size() && out.size()<limit) {
            out.add(rows.get(index));
            if(r.toString().length()>PAGE_BYTES && out.size()>1) { out.remove(out.size()-1); break; }
            index++;
        }
        if(index<rows.size()) r.addProperty("next_offset",index);
        return r;
    }
    private static JsonObject fail(String code) {
        JsonObject o=new JsonObject(); o.addProperty("success",false); o.addProperty("error_code",code); return o;
    }
    private static final class Rejection extends IOException { Rejection(String code){super(code);} }
}
