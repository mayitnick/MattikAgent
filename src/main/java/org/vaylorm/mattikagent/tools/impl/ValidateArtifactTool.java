package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.*;
import com.google.gson.stream.*;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Read-only snapshot validation. No plugin loading, script execution, reload, or source excerpts. */
public final class ValidateArtifactTool implements AgentTool {
    private static final int MAX_BYTES=1024*1024, MAX_DEPTH=40, MAX_NODES=20000, MAX_DIAGNOSTICS=20;
    private static final Pattern LOCATION=Pattern.compile("line (\\d+) column (\\d+)");
    private static final Pattern SHA=Pattern.compile("sha256:[0-9a-f]{64}");
    private final SecurityManager security;
    public ValidateArtifactTool(SecurityManager security) { this.security=Objects.requireNonNull(security); }
    @Override public String getName() { return "validate_artifact"; }
    @Override public String getDescription() {
        return "Read-only static validation of a saved YAML/JSON file, limited Denizen .dsc and ExecutableItems item structure. Returns exact file version and bounded diagnostics. Skript requires actual plugin validation. Does not reload, execute, or establish semantic/runtime correctness.";
    }
    @Override public JsonObject getParametersSchema() {
        JsonObject s=new JsonObject(), properties=new JsonObject();
        s.addProperty("type","object"); s.addProperty("additionalProperties",false);
        for(String key:List.of("path","expected_version")) {
            JsonObject p=new JsonObject(); p.addProperty("type","string");
            p.addProperty("description",key.equals("path")?"Server-relative allowed file path":"Optional exact sha256 version from read_config or write/edit result");
            properties.add(key,p);
        }
        s.add("properties",properties); JsonArray required=new JsonArray(); required.add("path"); s.add("required",required); return s;
    }

    @Override public JsonObject execute(JsonObject args) {
        Report r=new Report();
        try {
            if(args==null || !args.has("path") || args.keySet().stream().anyMatch(k->!Set.of("path","expected_version").contains(k)))
                return r.error("INVALID_ARGUMENTS","Supply path and optionally expected_version.");
            String path=string(args.get("path"));
            if(path.isBlank()||path.length()>512||path.chars().anyMatch(Character::isISOControl))
                return r.error("INVALID_ARGUMENTS","A bounded relative path is required.");
            String expected=args.has("expected_version")?string(args.get("expected_version")):null;
            if(expected!=null&&!SHA.matcher(expected).matches())
                return r.error("INVALID_ARGUMENTS","expected_version must be an exact sha256 snapshot version.");
            File file=security.validateAndResolvePath(path);
            Path canonical=SafeTextFile.canonical(file);
            String relative=path.replace('\\','/');
            r.result.addProperty("path",relative);
            synchronized(SafeTextFile.lock(canonical)) {
                if(!Files.exists(canonical,LinkOption.NOFOLLOW_LINKS)) return r.error("FILE_NOT_FOUND","No saved artifact exists.");
                if(!Files.isRegularFile(canonical,LinkOption.NOFOLLOW_LINKS)) return r.error("NOT_REGULAR_FILE","Expected a regular saved file.");
                if(Files.size(canonical)>MAX_BYTES) return r.error("VALIDATION_LIMIT","Artifact exceeds the 1 MiB validation cap.");
                SafeTextFile.Snapshot snapshot=SafeTextFile.read(canonical);
                if(snapshot.bytes().length>MAX_BYTES) return r.error("VALIDATION_LIMIT","Artifact exceeds the 1 MiB validation cap.");
                r.result.addProperty("version",snapshot.version());
                if(expected!=null&&!snapshot.version().equals(expected)) return r.error("VERSION_CONFLICT","Artifact changed. Validate the latest version.");
                String lower=relative.toLowerCase(Locale.ROOT);
                String ext=canonical.getFileName().toString().toLowerCase(Locale.ROOT);
                if(ext.endsWith(".json")) {
                    r.result.addProperty("format","json");
                    validateJson(snapshot.normalized(),r);
                } else if(ext.endsWith(".yml")||ext.endsWith(".yaml")||ext.endsWith(".dsc")) {
                    boolean denizen=ext.endsWith(".dsc");
                    boolean ei=!denizen && Path.of(relative).normalize().toString().replace('\\','/').toLowerCase(Locale.ROOT).startsWith("plugins/executableitems/items/");
                    r.result.addProperty("format",denizen?"denizen":ei?"executableitems":"yaml");
                    validateYaml(snapshot.normalized(),r,denizen,ei);
                } else {
                    r.result.addProperty("format",ext.endsWith(".sk")?"skript":"unsupported");
                    r.add("INFO","RUNTIME_VALIDATION_REQUIRED",ext.endsWith(".sk")?"Skript grammar depends on installed addons. Use plugin validation; no static syntax verdict is available.":"No parser for this file type.",null,null);
                }
                // Do not associate a stale diagnostic with a version no longer current.
                try { SafeTextFile.assertUnchanged(canonical,snapshot); }
                catch(IOException changed) { r.clear(); return r.error("VERSION_CONFLICT","Artifact changed during validation. Validate the latest version."); }
                return r.finish();
            }
        } catch(SecurityException e) { return r.error("FORBIDDEN_PATH","The artifact path is not permitted."); }
        catch(SafeTextFile.FileFailure e) { return r.error(e.code,"Cannot obtain a safe text snapshot."); }
        catch(IOException e) { return r.error("IO_ERROR","Cannot inspect the artifact safely."); }
        catch(IllegalArgumentException|IllegalStateException e) { return r.error("INVALID_ARGUMENTS","Invalid artifact arguments."); }
    }
    private static String string(JsonElement e) {
        if(e==null||!e.isJsonPrimitive()||!e.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
        return e.getAsString();
    }

    /**
     * A narrow prospective guard. Reject only definite parser syntax errors in standard
     * .yml/.yaml/.json; unsupported complexity, duplicate key policy and plugin-specific
     * structural checks are advisory. Denizen/Skript are deliberately not blocked.
     */
    static JsonObject prospectiveSyntaxError(Path path, byte[] bytes) {
        if(bytes.length>MAX_BYTES) return null;
        String name=path.getFileName().toString().toLowerCase(Locale.ROOT);
        if(!name.endsWith(".json")&&!name.endsWith(".yaml")&&!name.endsWith(".yml")) return null;
        String text=new String(bytes,java.nio.charset.StandardCharsets.UTF_8);
        if(text.startsWith("\uFEFF")) text=text.substring(1);
        Report report=new Report();
        if(name.endsWith(".json")) validateJson(SafeTextFile.normalize(text),report);
        else validateYaml(SafeTextFile.normalize(text),report,false,false);
        if(!report.syntax.equals("FAIL")) return null;
        for(JsonElement value:report.diagnostics) {
            JsonObject d=value.getAsJsonObject();
            String code=d.get("code").getAsString();
            if(!code.equals("YAML_PARSE_ERROR")&&!code.equals("JSON_PARSE_ERROR")) continue;
            JsonObject error=SafeTextFile.error("INVALID_ARTIFACT_SYNTAX","Candidate document has invalid syntax; fix it before writing/reloading.");
            error.addProperty("write_committed",false); error.addProperty("reload_executed",false);
            error.addProperty("validation_status","FAIL"); error.addProperty("semantic_verified",false);
            error.add("diagnostic",d.deepCopy());
            return error;
        }
        return null;
    }
    private static void validateYaml(String text,Report r,boolean denizen,boolean ei) {
        LoaderOptions options=new LoaderOptions();
        options.setAllowDuplicateKeys(false); options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(MAX_DEPTH); options.setCodePointLimit(MAX_BYTES);
        options.setTagInspector(tag -> true); // Node composition only; custom Bukkit tags are never constructed.
        // Compose nodes, never invoke constructors or deserialize arbitrary objects.
        Yaml yaml=new Yaml(new SafeConstructor(options));
        try {
            Iterator<Node> docs=yaml.composeAll(new StringReader(text)).iterator();
            Node root=docs.hasNext()?docs.next():null;
            Nodes walk=new Nodes(r);
            if(root!=null) walk.visit(root,0);
            if(docs.hasNext()) {
                if(ei||denizen) r.shape("MULTIPLE_DOCUMENTS","Plugin artifacts should be a single document.",docs.next());
                else { do { walk.visit(docs.next(),0); } while(docs.hasNext()); }
            }
            if(r.syntax.equals("UNSUPPORTED")) r.syntax="PASS";
            if(ei) {
                if(!(root instanceof MappingNode map)) r.shape("EI_ROOT_MAPPING","An EI item file must be a mapping.",root);
                else validateEi(map,r);
                if(r.structure.equals("UNSUPPORTED")) r.structure="PASS";
                r.add("INFO","EI_LIMITED_STRUCTURE","Known field shapes only; unknown/optional fields, materials, activator options and command semantics remain unverified.",null,null);
            } else if(denizen) {
                if(!(root instanceof MappingNode map)) r.shape("DENIZEN_ROOT_MAPPING","Expected named script containers in a mapping.",root);
                else {
                    for(NodeTuple tuple:map.getValue())
                        if(!(tuple.getValueNode() instanceof MappingNode)) r.shape("DENIZEN_CONTAINER_MAPPING","Expected a script container mapping.",tuple.getValueNode());
                }
                if(r.structure.equals("UNSUPPORTED")) r.structure="PASS";
                r.add("INFO","DENIZEN_YAML_APPROXIMATION","Generic YAML/container checks only. Denizen-specific preprocessing, commands, tags and event syntax require plugin validation.",null,null);
            }
        } catch(MarkedYAMLException e) {
            var mark=e.getProblemMark();
            r.syntax=denizen?"UNSUPPORTED":"FAIL";
            r.add(denizen?"WARNING":"ERROR","YAML_PARSE_ERROR",denizen?"Generic YAML could not parse this file. Denizen preprocessing may differ; use plugin validation.":"YAML parser rejected the document.",mark==null?null:mark.getLine()+1,mark==null?null:mark.getColumn()+1);
        } catch(Bound e) {
            r.syntax="UNSUPPORTED";
            r.add("WARNING","VALIDATION_LIMIT","YAML complexity exceeds safe static validation limits.",null,null);
        } catch(RuntimeException e) {
            r.syntax="UNSUPPORTED";
            r.add("WARNING","YAML_UNSUPPORTED","YAML parser could not safely inspect the document.",null,null);
        }
    }

    private static void validateEi(MappingNode map,Report r) {
        Node material=value(map,"material");
        if(material!=null&&!stringScalar(material)) r.shape("EI_MATERIAL_SCALAR","The material field should be a text scalar.",material);
        Node activators=value(map,"activators");
        if(activators==null) return;
        if(!(activators instanceof MappingNode groups)) { r.shape("EI_ACTIVATORS_MAPPING","The activators field should contain a mapping of activator IDs.",activators); return; }
        for(NodeTuple tuple:groups.getValue()) {
            Node n=tuple.getValueNode();
            if(!(n instanceof MappingNode item)) { r.shape("EI_ACTIVATOR_MAPPING","An activator should be a mapping.",n); continue; }
            Node option=value(item,"option");
            if(option!=null&&!stringScalar(option)) r.shape("EI_OPTION_SCALAR","The activator option should be a text scalar.",option);
            Node commands=value(item,"playerCommands");
            if(commands!=null) {
                if(!(commands instanceof SequenceNode sequence)) r.shape("EI_COMMAND_SEQUENCE","playerCommands should be a sequence.",commands);
                else for(Node entry:sequence.getValue()) if(!stringScalar(entry))
                    r.shape("EI_COMMAND_SCALAR","Each playerCommands entry should be text; quote YAML-sensitive commands.",entry);
            }
        }
    }
    private static boolean stringScalar(Node n) { return n instanceof ScalarNode && Tag.STR.equals(n.getTag()); }
    private static Node value(MappingNode n,String key) {
        for(NodeTuple t:n.getValue()) if(t.getKeyNode() instanceof ScalarNode s&&s.getValue().equals(key)) return t.getValueNode();
        return null;
    }
    private static final class Bound extends RuntimeException {}
    private static final class Nodes {
        final Report r;
        final Set<Node> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<Node> active=Collections.newSetFromMap(new IdentityHashMap<>());
        int count;
        Nodes(Report r) { this.r=r; }
        void visit(Node n,int depth) {
            if(depth>MAX_DEPTH||++count>MAX_NODES) throw new Bound();
            if(active.contains(n)) throw new Bound();
            if(!seen.add(n)) return;
            active.add(n);
            if(n instanceof MappingNode m) {
                Set<String> keys=new HashSet<>();
                for(NodeTuple t:m.getValue()) {
                    Node key=t.getKeyNode();
                    if(key instanceof ScalarNode scalar) {
                        // Textual duplicate key check. Implicit scalar equivalence and merge semantics are not interpreted.
                        if(!keys.add(scalar.getValue())) r.syntaxError("DUPLICATE_YAML_KEY","Duplicate YAML mapping key.",key);
                    } else {
                        r.add("WARNING","COMPLEX_YAML_KEY","Complex mapping keys are not semantically checked.",null,null);
                    }
                    visit(key,depth+1); visit(t.getValueNode(),depth+1);
                }
            } else if(n instanceof SequenceNode sequence) for(Node item:sequence.getValue()) visit(item,depth+1);
            active.remove(n);
        }
    }

    private static void validateJson(String text,Report r) {
        try(JsonReader in=new JsonReader(new StringReader(text))) {
            in.setStrictness(Strictness.STRICT);
            int[] count={0};
            readJson(in,r,0,count);
            if(in.peek()!=JsonToken.END_DOCUMENT) throw new IOException();
            if(r.syntax.equals("UNSUPPORTED")) r.syntax="PASS";
        } catch(Bound e) {
            r.syntax="UNSUPPORTED"; r.add("WARNING","VALIDATION_LIMIT","JSON complexity exceeds safe static validation limits.",null,null);
        } catch(IOException|IllegalStateException e) {
            int[] loc=location(e.getMessage());
            r.syntax="FAIL"; r.add("ERROR","JSON_PARSE_ERROR","Strict JSON parser rejected the document.",loc[0]==0?null:loc[0],loc[1]==0?null:loc[1]);
        }
    }
    private static void readJson(JsonReader in,Report r,int depth,int[] count) throws IOException {
        if(depth>MAX_DEPTH||++count[0]>MAX_NODES) throw new Bound();
        switch(in.peek()) {
            case BEGIN_OBJECT -> {
                in.beginObject(); Set<String> keys=new HashSet<>();
                while(in.hasNext()) {
                    int[] loc=location(in.toString()); String key=in.nextName();
                    if(!keys.add(key)) { r.syntax="FAIL"; r.add("ERROR","DUPLICATE_JSON_KEY","Duplicate JSON object key.",loc[0]==0?null:loc[0],loc[1]==0?null:loc[1]); }
                    readJson(in,r,depth+1,count);
                }
                in.endObject();
            }
            case BEGIN_ARRAY -> { in.beginArray(); while(in.hasNext()) readJson(in,r,depth+1,count); in.endArray(); }
            case STRING,NUMBER -> in.nextString();
            case BOOLEAN -> in.nextBoolean();
            case NULL -> in.nextNull();
            default -> throw new IOException();
        }
    }
    private static int[] location(String text) {
        if(text!=null) {
            Matcher m=LOCATION.matcher(text);
            if(m.find()) try { return new int[]{Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2))}; } catch(NumberFormatException ignored) {}
        }
        return new int[]{0,0};
    }

    private static final class Report {
        final JsonObject result=new JsonObject(); final JsonArray diagnostics=new JsonArray();
        String syntax="UNSUPPORTED",structure="UNSUPPORTED";
        boolean omitted;
        Report(){ result.add("diagnostics",diagnostics); result.addProperty("runtime_status","UNVERIFIED"); result.addProperty("semantic_verified",false); }
        void add(String severity,String code,String message,Integer line,Integer column) {
            if(diagnostics.size()>=MAX_DIAGNOSTICS) { omitted=true; return; }
            JsonObject d=new JsonObject(); d.addProperty("severity",severity); d.addProperty("code",code); d.addProperty("message",message);
            if(line!=null) d.addProperty("line",line); if(column!=null) d.addProperty("column",column); diagnostics.add(d);
        }
        void syntaxError(String code,String msg,Node n) { syntax="FAIL"; at("ERROR",code,msg,n); }
        void shape(String code,String msg,Node n) { structure="FAIL"; at("ERROR",code,msg,n); }
        void at(String severity,String code,String message,Node n) {
            var mark=n==null?null:n.getStartMark();
            add(severity,code,message,mark==null?null:mark.getLine()+1,mark==null?null:mark.getColumn()+1);
        }
        JsonObject finish() {
            result.addProperty("success",true); result.addProperty("syntax_status",syntax); result.addProperty("structure_status",structure);
            result.addProperty("diagnostics_truncated",omitted);
            result.addProperty("validation_status",syntax.equals("FAIL")||structure.equals("FAIL")?"FAIL":syntax.equals("PASS")?"PASS":"UNSUPPORTED");
            return result;
        }
        JsonObject error(String code,String msg) {
            result.addProperty("success",false); result.addProperty("error_code",code); result.addProperty("validation_status","UNSUPPORTED");
            result.addProperty("syntax_status","UNSUPPORTED"); result.addProperty("structure_status","UNSUPPORTED");
            add("ERROR",code,msg,null,null); result.addProperty("diagnostics_truncated",omitted); return result;
        }
        void clear() { while(diagnostics.size()>0) diagnostics.remove(diagnostics.size()-1); omitted=false; }
    }
}