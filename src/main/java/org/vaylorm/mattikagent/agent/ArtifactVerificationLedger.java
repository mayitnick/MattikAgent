package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.tools.NamedReload;

import java.util.*;
import java.util.regex.Pattern;

/** Ordered, typed receipts. Static validation, plugin reload reports and observed
 * gameplay are distinct evidence; a global reload does not certify individual items. */
final class ArtifactVerificationLedger {
    private static final Set<String> WRITES = Set.of("write_config", "edit_file", "patch_yaml_config", "rollback_file");
    private static final Pattern VERSION = Pattern.compile("sha256:[a-f0-9]{64}");
    private static final Pattern EI_RELOAD = Pattern.compile("(?i)^/?(?:executableitems:)?(?:ei|executableitems)\\s+reload$");
    private static final int CAP = 512;

    private enum State { PENDING, PASS, FAIL, UNSUPPORTED, VERSION_CHANGED, UNKNOWN_VERSION, DELETED }
    private enum Load { NONE, EI_GLOBAL, DENIZEN_GLOBAL, SKRIPT_NAMED }
    private record Entry(String version, State state, Load load) {}
    record Check(boolean supported, String reason) {}
    private final Map<String, Entry> files = new LinkedHashMap<>();
    // Include observed non-mutated scripts when determining whether a basename is ambiguous.
    private final Set<String> knownSkriptPaths = new LinkedHashSet<>();
    private boolean overflow;
    private boolean skriptScopeOverflow;
    private boolean gameplayOverflow;

    synchronized void record(String name, JsonObject args, JsonObject receipt, boolean definiteSuccess) {
        if (receipt == null) return;
        String rawPath = text(receipt, name.equals("delete_file") ? "deleted_path" : "path");
        if (rawPath.isBlank() && !name.equals("delete_file")) rawPath = text(args, "path");
        String path = canonical(rawPath);
        boolean committedWrite=WRITES.contains(name)&&flag(receipt,"write_committed");
        if(committedWrite && path.isEmpty()) { overflow=true; return; }
        Entry previous = files.get(path);
        String observed = text(receipt, "version");
        if ((committedWrite || definiteSuccess && (name.equals("read_config") || name.equals("validate_artifact"))) && isSkript(path)) {
            if (knownSkriptPaths.size() >= CAP && !knownSkriptPaths.contains(path)) skriptScopeOverflow = true;
            else knownSkriptPaths.add(path);
            // Newly observed basename collisions invalidate an earlier named report.
            files.replaceAll((p,e)->e.load==Load.SKRIPT_NAMED
                    && !uniqueSkriptPath(basename(p)).equals(p)?new Entry(e.version,e.state,Load.NONE):e);
        }
        // Even a failed validation may report a changed exact version. A failed
        // validator is not PASS, and a conflict without reported hash is still unknown.
        if (previous != null && previous.state == State.DELETED && name.equals("read_config")
                && definiteSuccess && isVersion(observed)) {
            files.put(path,new Entry("",State.VERSION_CHANGED,Load.NONE));
        } else if (previous != null && previous.state != State.DELETED) {
            if (name.equals("read_config") && definiteSuccess && isVersion(observed) && !previous.version.equals(observed)
                    || name.equals("validate_artifact") && "VERSION_CONFLICT".equals(text(receipt, "error_code"))) {
                files.put(path, new Entry(previous.version, State.VERSION_CHANGED, Load.NONE));
            } else if (name.equals("validate_artifact") && !definiteSuccess
                    && "FAIL".equals(text(receipt,"validation_status"))) {
                files.put(path, new Entry(previous.version, State.FAIL, Load.NONE));
            }
        }
        if (committedWrite && eligible(path)) {
            if (!mayTrack(path)) return;
            String version = text(receipt, "version");
            // The file write receipt is independent of an optional reload; even an
            // unknown reload must not erase the committed revision.
            files.put(path, new Entry(version, isVersion(version) ? State.PENDING : State.UNKNOWN_VERSION, Load.NONE));
        }
        if (!definiteSuccess) return;
        if (name.equals("delete_file")) {
            // A committed deletion proves only absence on disk. A plugin could
            // still retain loaded logic. Keep a separate gameplay tombstone.
            if (isGameplay(path)) {
                if (mayTrack(path)) files.put(path, new Entry("", State.DELETED, Load.NONE));
            } else files.remove(path);
            knownSkriptPaths.remove(path);
            return;
        }
        if (name.equals("validate_artifact")) {
            Entry old = files.get(path);
            if (old == null || old.state == State.DELETED) return;
            String version = text(receipt, "version");
            if (!isVersion(version)) return;
            if (!old.version.equals(version)) {
                files.put(path, new Entry(old.version, State.VERSION_CHANGED, Load.NONE));
                return; // never silently validate someone else's newer bytes
            }
            State state;
            try { state = State.valueOf(text(receipt, "validation_status")); }
            catch (IllegalArgumentException ex) { return; }
            if (state == State.PASS || state == State.FAIL || state == State.UNSUPPORTED)
                files.put(path, new Entry(old.version, state, state == State.FAIL ? Load.NONE : old.load));
        }
        if (flag(receipt, "reload_verified") && !text(receipt, "reload_receipt").isBlank()
                && (name.equals("execute_command") || WRITES.contains(name) && flag(receipt,"write_committed"))) {
            boolean direct = name.equals("execute_command");
            String command = text(receipt, direct ? "command" : "reload_command");
            if (command.isBlank()) command = text(args, direct ? "command" : "reload_command");
            String status = text(receipt, direct ? "verification_status" : "reload_status");
            if ("EXECUTABLEITEMS_RELOAD_REPORTED".equals(status) && EI_RELOAD.matcher(command.strip()).matches()) {
                files.replaceAll((p,e) -> isEiItem(p) ? load(e,Load.EI_GLOBAL) : e);
            } else if ("DENIZEN_SCRIPTS_RELOAD_REPORTED".equals(status) && NamedReload.denizenScripts(command)) {
                files.replaceAll((p,e) -> isDenizen(p) ? load(e,Load.DENIZEN_GLOBAL) : e);
            } else if ("NAMED_SKRIPT_RELOAD_REPORTED".equals(status)) {
                String target = NamedReload.skriptBasename(command);
                String exact = uniqueSkriptPath(target);
                if (!exact.isBlank() && files.containsKey(exact))
                    files.put(exact, load(files.get(exact),Load.SKRIPT_NAMED));
            }
        }
    }

    private boolean mayTrack(String path) {
        if (!files.containsKey(path) && files.size() >= CAP) { overflow = true; gameplayOverflow |= isGameplay(path); return false; }
        return true;
    }

    private static Entry load(Entry e, Load scope) {
        // A report after a known conflict, failure or deletion does not resolve it.
        if (!isVersion(e.version) || EnumSet.of(State.VERSION_CHANGED,State.FAIL,State.DELETED,State.UNKNOWN_VERSION).contains(e.state))
            return e;
        return new Entry(e.version,e.state,scope);
    }

    private String uniqueSkriptPath(String target) {
        if (target.isBlank() || skriptScopeOverflow) return "";
        // Exact spelling is the minimum proof. A case-only collision is ambiguous
        // too (plugin lookup may be case-insensitive even on a sensitive filesystem).
        List<String> matches = knownSkriptPaths.stream().filter(p -> basename(p).equalsIgnoreCase(target)).toList();
        return matches.size()==1 && basename(matches.getFirst()).equals(target) ? matches.getFirst() : "";
    }

    synchronized Check check() {
        List<Map.Entry<String, Entry>> pending = files.entrySet().stream()
                .filter(e -> EnumSet.of(State.PENDING, State.FAIL, State.VERSION_CHANGED, State.UNKNOWN_VERSION).contains(e.getValue().state)).toList();
        if (pending.isEmpty() && !overflow) return new Check(true, "");
        StringJoiner targets = new StringJoiner("; ");
        for (var item : pending.stream().limit(5).toList()) {
            Entry e = item.getValue();
            targets.add(item.getKey() + " [" + e.state + ", expected_version=" + e.version + "]");
        }
        String reason = "Changed artifact checks incomplete (" + pending.size() + "): " + targets
                + ". Call validate_artifact for the exact current revision. Fix FAIL diagnostics within the authorized task, then revalidate. "
                + "VERSION_CHANGED means the file differs from the committed revision: inspect and reconcile safely; never overwrite another writer just to pass. "
                + "UNKNOWN_VERSION means a committed write lacked an exact hash; obtain explicit current revision evidence. "
                + "If unable to validate, report the limitation; do not claim gameplay verification or run unsolicited reload/test actions.";
        if (overflow) reason += " Artifact tracking capacity exceeded; do not claim all files verified.";
        return new Check(false, reason);
    }

    synchronized GameplayVerification.Assessment gameplayAssessment() {
        var changed = files.entrySet().stream().filter(e -> isGameplay(e.getKey())).toList();
        boolean any = !changed.isEmpty() || gameplayOverflow;
        boolean ready = any && !gameplayOverflow && changed.stream().allMatch(e -> ready(e.getKey(),e.getValue()));
        boolean admin = any && !gameplayOverflow && changed.stream().allMatch(e -> adminVerifiable(e.getValue()));
        StringJoiner hints = new StringJoiner("; ");
        for(var item:changed.stream().filter(e -> !ready(e.getKey(),e.getValue())).limit(5).toList()) {
            String p=item.getKey(); Entry e=item.getValue();
            if(e.state==State.DELETED) { hints.add(p + ": deleted on disk, unload not verified; request explicit runtime absence check"); continue; }
            if(!adminVerifiable(e)) { hints.add(p + ": validate exact committed revision ("+e.state+")"); continue; }
            if(isSkript(p)) {
                String target=basename(p);
                // Skript joins command arguments with spaces; quoted characters
                // can remain literal in Bukkit command dispatch.
                String command="sk reload "+target;
                if(!uniqueSkriptPath(target).equals(p) || !NamedReload.skriptBasename(command).equals(target))
                    hints.add(p+": named reload scope ambiguous; verify exact script manually");
                else hints.add(p+": "+command);
            } else if(isDenizen(p)) hints.add(p+": denizen reload scripts (global report only)");
            else if(isEiItem(p)) hints.add(p+": ei reload (global report only)");
        }
        if(gameplayOverflow) hints.add("tracking capacity exceeded; do not claim completion");
        boolean deletionOnly=any&&!gameplayOverflow&&changed.stream().allMatch(e->e.getValue().state==State.DELETED);
        return new GameplayVerification.Assessment(any,ready,changed.stream().map(Map.Entry::getKey).toList(),admin,hints.toString(),deletionOnly);
    }

    private static boolean adminVerifiable(Entry e) {
        return isVersion(e.version) && (e.state==State.PASS || e.state==State.UNSUPPORTED);
    }

    private static boolean ready(String path, Entry e) {
        if(!adminVerifiable(e)) return false;
        // Skript lacks a static validator; the exact named runtime reload is its
        // preflight instead. The ledger continues to report UNSUPPORTED statically.
        if(isSkript(path)) return e.load==Load.SKRIPT_NAMED;
        if(e.state!=State.PASS) return false;
        return isEiItem(path) && e.load==Load.EI_GLOBAL || isDenizen(path) && e.load==Load.DENIZEN_GLOBAL;
    }

    synchronized String summary() {
        // Deleted files have no remaining static artifact to check; gameplayAssessment
        // keeps their tombstones for the separate runtime unload check.
        var live=files.values().stream().filter(e->e.state!=State.DELETED).toList();
        if (live.isEmpty() && !overflow) return "";
        long passed=live.stream().filter(e->e.state==State.PASS).count();
        long failed=live.stream().filter(e->e.state==State.FAIL).count();
        long unsupported=live.stream().filter(e->e.state==State.UNSUPPORTED).count();
        long pending=live.size()-passed-failed-unsupported;
        long ei=live.stream().filter(e->e.load==Load.EI_GLOBAL).count();
        long denizen=live.stream().filter(e->e.load==Load.DENIZEN_GLOBAL).count();
        long named=live.stream().filter(e->e.load==Load.SKRIPT_NAMED).count();
        return "Проверка артефактов: "+passed+" статически проверено, "+failed+" с ошибками, "
                +unsupported+" без доступного валидатора, "+pending+" не проверено. "
                +"После текущих ревизий получены отчёты перезагрузки: EI (глобальный) — "+ei
                +", Denizen (глобальный) — "+denizen+", Skript (по имени) — "+named
                +". Глобальные отчёты не подтверждают загрузку отдельного файла; игровая механика не проверена."
                +(overflow?" Часть изменений не вошла в лимит учёта.":"");
    }

    private static boolean eligible(String path) { return path.toLowerCase(Locale.ROOT).matches(".*\\.(yml|yaml|json|dsc|sk)$"); }
    private static boolean isEiItem(String path) {
        String p=path.toLowerCase(Locale.ROOT); return p.startsWith("plugins/executableitems/items/") && (p.endsWith(".yml")||p.endsWith(".yaml"));
    }
    private static boolean isDenizen(String path) {
        String p=path.toLowerCase(Locale.ROOT); return p.startsWith("plugins/denizen/scripts/") && p.endsWith(".dsc");
    }
    private static boolean isSkript(String path) {
        String p=path.toLowerCase(Locale.ROOT); return p.startsWith("plugins/skript/scripts/") && p.endsWith(".sk");
    }
    private static boolean isGameplay(String path) { return isSkript(path)||isDenizen(path)||isEiItem(path); }
    private static boolean isVersion(String version) { return VERSION.matcher(version).matches(); }
    private static String basename(String path) { return path.substring(path.lastIndexOf('/')+1); }

    /** Normalize relative separators/dot segments only. Preserve filename spelling:
     * different-case files may coexist, and the ledger does not have a filesystem
     * handle that can prove two paths alias the same object. */
    private static String canonical(String path) {
        if (path == null || path.isBlank() || path.length() > 1024 || path.codePoints().anyMatch(Character::isISOControl)) return "";
        path=path.replace('\\','/');
        if(path.startsWith("/") || path.contains(":")) return "";
        Deque<String> parts=new ArrayDeque<>();
        for(String part:path.split("/")) {
            if(part.isEmpty() || part.equals(".")) continue;
            if(part.equals("..")) { if(parts.isEmpty()) return ""; parts.removeLast(); }
            else parts.addLast(part);
        }
        return String.join("/",parts);
    }
    private static String text(JsonObject obj, String key) {
        if (obj == null) return "";
        JsonElement v=obj.get(key);
        return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isString()?v.getAsString():"";
    }
    private static boolean flag(JsonObject obj, String key) {
        if(obj==null) return false;
        JsonElement v=obj.get(key);
        return v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isBoolean()&&v.getAsBoolean();
    }
}
