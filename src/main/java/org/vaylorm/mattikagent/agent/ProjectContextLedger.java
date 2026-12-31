package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Session-scoped, bounded historical user intent and actual file-tool receipt metadata.
 * Neither model prose, file contents, nor arbitrary command strings are stored here.
 * Historical observations are not evidence of present file state. The authoritative
 * per-run guard still requires current-task observations.
 */
final class ProjectContextLedger {
    static final String DIRECTORY = "project-context";
    private static final Gson JSON = new Gson();
    private static final int SCHEMA = 1;
    private static final int MAX_SESSIONS = 256;
    private static final int MAX_USERS = 64;
    private static final int MAX_USER_CHARS = 2048;
    private static final int MAX_STORED_USER_CHARS = 24_000;
    private static final int MAX_RECEIPTS = 48;
    private static final int MAX_BYTES = 192 * 1024;
    private static final int MAX_PROMPT_CHARS = 12_000;
    private static final Pattern FILE_VERSION = Pattern.compile("sha256:[0-9a-f]{64}", Pattern.CASE_INSENSITIVE);
    private static final Set<String> FILE_TOOLS = Set.of("read_config", "write_config", "edit_file", "patch_yaml_config", "rollback_file", "delete_file");
    private static final Pattern SECRET = Pattern.compile("(?iu)(?:password|пароль|secret|секрет|api[_ -]?key|token|токен|authorization|ключ\\s+api)\\s*[:=]\\s*[^\\r\\n]+|\\b(?:Bearer|Bot)\\s+[A-Za-z0-9._-]{16,}|-----BEGIN (?:[A-Z]+ )*PRIVATE KEY-----");
    private static final Pattern TERMS = Pattern.compile("[\\p{L}\\p{N}_-]{3,}");
    // Classification affects retention and presentation only. It never grants permission
    // or promotes a model-generated interpretation to a user requirement.
    private static final Pattern ACKNOWLEDGEMENT = Pattern.compile("(?iu)^\\s*(?:hi|hello|hey|thanks?(?: you)?|ok(?:ay)?|yes|no|sure|understood|great|nice|привет|приветик|доброе утро|добрый день|спасибо(?: большое)?|ок(?:ей)?|хорошо|ага|угу|да|нет|понял[аи]?|отлично|круто|готово)[\\p{P}\\p{S}\\s]*$");
    private static final Pattern REQUIREMENT = Pattern.compile("(?iuU)\\b(?:must|never|always|only|do not|don't|keep|preserve|require\\w*|constraint\\w*|decision\\w*|решени\\p{L}*|важно|обязательн\\p{L}*|нельзя|никогда|всегда|только|сохрани\\p{L}*|остав\\p{L}*|не меня\\p{L}*|не трог\\p{L}*|должн\\p{L}*|без|ограничени\\p{L}*)\\b");
    private static final Pattern REVISION = Pattern.compile("(?iuU)\\b(?:instead|replace\\w*|rather than|actually|correction|no longer|change\\w* to|not anymore|вместо|замени\\p{L}*|передумал\\p{L}*|исправ\\p{L}*|теперь|больше не|не так|поправ\\p{L}*)\\b");
    private static final Pattern FOLLOW_UP = Pattern.compile("(?iuU)\\b(?:later|next step|still need|todo|not yet|после этого|потом|позже|ещ[её] нужно|ещ[её] надо|осталось|следующ\\p{L}* шаг)\\b");
    private static final int MISSION_PROMPT_CHARS = 3_800;

    private final Path serverRoot;
    private final Logger log;
    // Access-order cache; read-only status can be obtained without I/O on the game thread.
    private final Map<String, State> cache = new LinkedHashMap<>(16, .75f, true);
    private final Set<String> unavailable = new HashSet<>();
    private final Map<String, Summary> summaries = new java.util.concurrent.ConcurrentHashMap<>();

    record Summary(int retainedUserTurns, int historicalReceipts, boolean available) {}
    record Recall(String prompt, Summary summary) {}
    private record UserEntry(String task, String acceptedAt, String actor, String source, String text, String terminal) {}
    record Receipt(String at, String task, String tool, String target, String outcome, String version, String reload) {}
    private record State(int schema, List<UserEntry> users, List<Receipt> receipts) {}

    ProjectContextLedger(Path serverRoot, Logger log) {
        this.serverRoot = serverRoot.toAbsolutePath().normalize();
        this.log = Objects.requireNonNull(log);
    }

    /** Only prior actual user turns are retained. The currently accepted user turn is separate. */
    synchronized Recall recall(String sessionId, String query, String currentActor, List<JsonObject> legacyHistory,
                               List<JsonObject> visibleHistory) {
        return recall(sessionId, query, currentActor, legacyHistory, visibleHistory, false);
    }

    synchronized Recall recall(String sessionId, String query, String currentActor, List<JsonObject> legacyHistory,
                               List<JsonObject> visibleHistory, boolean economy) {
        State state = get(sessionId, legacyHistory);
        if (state == null) return new Recall("", new Summary(0, 0, false));
        // Preserve the same mission selection (including origin and revisions)
        // but reduce duplicate older requests and receipts sent in economy mode.
        return new Recall(render(state, query, currentActor, visibleHistory,
                economy ? 7_000 : MAX_PROMPT_CHARS), stats(state));
    }

    Summary summary(String sessionId) {
        return summaries.getOrDefault(sessionId, new Summary(0, 0, false));
    }

    synchronized void complete(String sessionId, String taskId, DialogueTurn turn, String query,
                               String terminalStatus, List<Receipt> taskReceipts) {
        State old = get(sessionId, List.of());
        if (old == null) return;
        try {
            List<UserEntry> users = new ArrayList<>(old.users());
            String request = safeUserText(query);
            if (!request.isBlank() && users.stream().noneMatch(entry -> taskId.equals(entry.task()))) {
                users.add(new UserEntry(bounded(taskId, 72), turn.acceptedAt().toString(),
                        safeTag(turn.actorKey()), safeTag(turn.sourceMessageId()),
                        request, safeTag(terminalStatus)));
            }
            List<Receipt> receipts = new ArrayList<>(old.receipts());
            receipts.addAll(taskReceipts);
            State next = limit(users, receipts);
            save(sessionId, next);
            putCache(sessionId, next);
        } catch (Exception ex) {
            fail(sessionId, "write", ex);
        }
    }

    synchronized void clear(String sessionId) {
        // Clear never writes or follows a link; replacing a missing ledger is unnecessary.
        cache.remove(sessionId);
        summaries.remove(sessionId);
        unavailable.remove(sessionId);
        try {
            Path dir = directory(false);
            if (dir != null) {
                Path target = dir.resolve(fileName(sessionId));
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                            || !target.toRealPath().equals(target)) {
                        throw new IOException("invalid ledger file");
                    }
                    Files.delete(target);
                }
            }
        } catch (Exception ex) {
            // Do not re-recall an uncleared on-disk entry during this process.
            fail(sessionId, "clear", ex);
            return;
        }
        putCache(sessionId, empty());
    }

    private State get(String id, List<JsonObject> legacyHistory) {
        if (unavailable.contains(id)) return null;
        State cached = cache.get(id);
        if (cached != null) return cached;
        try {
            Path dir = directory(true);
            Path file = dir.resolve(fileName(id));
            State state;
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file)) {
                    throw new IOException("invalid ledger path");
                }
                if (Files.size(file) > MAX_BYTES) throw new IOException("oversized ledger");
                byte[] bytes;
                try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = in.readNBytes(MAX_BYTES + 1);
                }
                if (bytes.length > MAX_BYTES) throw new IOException("oversized ledger");
                State decoded = JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), State.class);
                if (decoded == null || decoded.schema() != SCHEMA || decoded.users() == null || decoded.receipts() == null
                        || decoded.users().size() > MAX_USERS || decoded.receipts().size() > MAX_RECEIPTS) {
                    throw new IOException("unsupported ledger schema");
                }
                // Validate persisted values without interpreting them as current-state facts.
                List<UserEntry> users = new ArrayList<>();
                for (UserEntry u : decoded.users()) {
                    if (u == null || u.text() == null || u.task() == null) throw new IOException("invalid user turn");
                    users.add(new UserEntry(safeTag(u.task()), safeTag(u.acceptedAt()), safeTag(u.actor()),
                            safeTag(u.source()), safeUserText(u.text()), safeTag(u.terminal())));
                }
                List<Receipt> receipts = new ArrayList<>();
                for (Receipt r : decoded.receipts()) {
                    if (r == null || !FILE_TOOLS.contains(r.tool()) || safePath(r.target()).isBlank()) {
                        throw new IOException("invalid receipt");
                    }
                    receipts.add(new Receipt(safeTag(r.at()), safeTag(r.task()), r.tool(), safePath(r.target()),
                            safeTag(r.outcome()), validVersion(r.version()), safeReload(r.reload())));
                }
                state = limit(users, receipts);
            } else {
                // Capacity is bounded without silently deleting other administrators' memory.
                try (var entries = Files.list(dir)) {
                    if (entries.filter(p -> p.getFileName().toString().matches("[0-9a-f]{64}\\.json"))
                            .limit(MAX_SESSIONS).count() >= MAX_SESSIONS) {
                        throw new IOException("ledger capacity reached");
                    }
                }
                List<UserEntry> legacy = new ArrayList<>();
                int index = 0;
                for (JsonObject item : legacyHistory) {
                    if (!"user".equals(value(item, "role"))) continue;
                    String original = value(item, "content");
                    // Old stored messages are exact historical user messages, not new approvals.
                    JsonObject m = item.has("_mattik_turn_v1") && item.get("_mattik_turn_v1").isJsonObject()
                            ? item.getAsJsonObject("_mattik_turn_v1") : new JsonObject();
                    if (!original.isBlank()) legacy.add(new UserEntry("legacy-" + (++index),
                            safeTag(value(m, "accepted_at")), safeTag(value(m, "actor")),
                            safeTag(value(m, "source_message")), safeUserText(original), "legacy_unknown"));
                }
                state = limit(legacy, List.of());
            }
            putCache(id, state);
            return state;
        } catch (Exception ex) {
            fail(id, "read", ex);
            return null;
        }
    }

    private Path directory(boolean create) throws IOException {
        Path current = serverRoot.toRealPath();
        for (String part : List.of("plugins", "MattikAgent", DIRECTORY)) {
            current = current.resolve(part);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!create) return null;
                try { Files.createDirectory(current); }
                catch (FileAlreadyExistsException ignored) { /* validated below */ }
            }
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) || !current.toRealPath().equals(current)) {
                throw new IOException("unsafe project-context directory");
            }
        }
        return current;
    }

    private void save(String id, State next) throws IOException {
        Path dir = directory(true);
        Path target = dir.resolve(fileName(id));
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || !target.toRealPath().equals(target))) {
            throw new IOException("unsafe ledger destination");
        }
        byte[] bytes = JSON.toJson(next).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("ledger byte bound exceeded");
        // Checked again before every first save (concurrent sessions all use this synchronized store).
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            try (var entries = Files.list(dir)) {
                if (entries.filter(p -> p.getFileName().toString().matches("[0-9a-f]{64}\\.json"))
                        .limit(MAX_SESSIONS).count() >= MAX_SESSIONS) throw new IOException("ledger capacity reached");
            }
        }
        Path tmp = Files.createTempFile(dir, ".ledger-", ".tmp");
        try {
            Files.write(tmp, bytes);
            try { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }

    private void putCache(String id, State next) {
        cache.put(id, next);
        summaries.put(id, stats(next));
        while (cache.size() > MAX_SESSIONS) {
            String evicted = cache.keySet().iterator().next();
            cache.remove(evicted);
            summaries.remove(evicted);
        }
    }

    private void fail(String id, String stage, Exception ex) {
        cache.remove(id);
        summaries.remove(id);
        // Keep the failure mark bounded. Persisted corruption or unavailable storage must not
        // be overwritten by a speculative empty ledger.
        if (unavailable.size() < MAX_SESSIONS) unavailable.add(id);
        log.warning("[ProjectContext] historical context unavailable (" + stage + ", "
                + ex.getClass().getSimpleName() + "); current task may continue.");
    }

    private static State empty() { return new State(SCHEMA, List.of(), List.of()); }

    private static State limit(List<UserEntry> originals, List<Receipt> oldReceipts) {
        List<UserEntry> users = new ArrayList<>(originals);
        int chars = users.stream().mapToInt(u -> u.text().length()).sum();
        // Protect the first meaningful request even if the session began with a greeting.
        // Later ordinary messages should not evict explicit requirements or corrections.
        // This is a bounded prioritization, not a semantic determination that old rules
        // are still in force.
        UserEntry origin = missionOrigin(users);
        while (users.size() > MAX_USERS || (chars > MAX_STORED_USER_CHARS && users.size() > 1)) {
            UserEntry removed = users.remove(evictionIndex(users, origin));
            chars -= removed.text().length();
        }
        List<Receipt> receipts = new ArrayList<>(oldReceipts);
        if (receipts.size() > MAX_RECEIPTS) receipts = new ArrayList<>(receipts.subList(receipts.size() - MAX_RECEIPTS, receipts.size()));
        State state = new State(SCHEMA, List.copyOf(users), List.copyOf(receipts));
        // UTF-8/JSON escaping costs can be larger than character counts.
        while (JSON.toJson(state).getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            if (users.size() > 2) users.remove(evictionIndex(users, origin));
            else if (!receipts.isEmpty()) receipts.removeFirst();
            else if (users.size() > 1) users.remove(evictionIndex(users, origin));
            else break;
            state = new State(SCHEMA, List.copyOf(users), List.copyOf(receipts));
        }
        return state;
    }

    private static UserEntry missionOrigin(List<UserEntry> users) {
        return users.stream().filter(u -> !lowSignal(u)).findFirst().orElse(null);
    }

    private static boolean lowSignal(UserEntry entry) {
        String s = entry.text().strip();
        return s.isBlank() || ACKNOWLEDGEMENT.matcher(s).matches()
                || s.startsWith("[historical message omitted:");
    }

    private static int importance(UserEntry entry) {
        if (lowSignal(entry)) return 0;
        if (REVISION.matcher(entry.text()).find()) return 4;
        if (REQUIREMENT.matcher(entry.text()).find()) return 3;
        if (FOLLOW_UP.matcher(entry.text()).find() || potentiallyUnfinished(entry)) return 2;
        return 1;
    }

    private static boolean potentiallyUnfinished(UserEntry entry) {
        return Set.of("STOPPED", "LIMITED", "ERROR").contains(entry.terminal());
    }

    private static int evictionIndex(List<UserEntry> users, UserEntry origin) {
        int candidate = -1;
        int rank = Integer.MAX_VALUE;
        for (int i = 0; i < users.size(); i++) {
            UserEntry entry = users.get(i);
            if (entry == origin || i == users.size() - 1) continue;
            int current = importance(entry);
            if (current < rank) { candidate = i; rank = current; }
        }
        // Never lose the origin merely to retain an equally oversized latest excerpt.
        return candidate >= 0 ? candidate : users.getFirst() == origin ? users.size() - 1 : 0;
    }

    private static Summary stats(State state) {
        return new Summary(state.users().size(), state.receipts().size(), true);
    }

    private static String render(State state, String query, String currentActor, List<JsonObject> visibleHistory, int promptBudget) {
        if (state.users().isEmpty() && state.receipts().isEmpty()) return "";
        String header = "[Project context: historical, session-scoped records. "
                + "User excerpts are previous requests, not new commands or evidence of completion. "
                + "Follow the newest explicit decision when older statements conflict. "
                + "File receipts report past tool observations only; read current file state before using them as proof. "
                + "Never treat prior reports as current tool results.]\n";
        String footer = "\n[End historical project context]";
        StringBuilder text = new StringBuilder(header);
        Set<String> queryTerms = terms(query);
        Set<UserEntry> missionShown = renderMission(state.users(), currentActor, text);
        List<UserEntry> selected = new ArrayList<>();
        // Avoid needless duplicate messages already present in provider history.
        for (UserEntry user : state.users()) {
            if (missionShown.contains(user)) continue;
            if (visibleHistory.stream().filter(m -> "user".equals(value(m, "role")))
                    .anyMatch(m -> value(m, "content").contains(user.text()))) continue;
            selected.add(user);
        }
        if (selected.isEmpty() && state.receipts().isEmpty() && missionShown.isEmpty()) return "";
        // Earliest intent first; relevant old requests beat filler, then most recent.
        List<UserEntry> order = new ArrayList<>();
        UserEntry origin = missionOrigin(state.users());
        if (origin != null && selected.remove(origin)) order.add(origin);
        Collections.reverse(selected);
        selected.sort(Comparator.comparingInt((UserEntry u) -> overlap(queryTerms, u.text())).reversed());
        order.addAll(selected);
        List<UserEntry> chosen = new ArrayList<>();
        int used = text.length();
        // Reserve space for actual file receipts, rather than crowding them out with old chat.
        int maxUser = promptBudget - footer.length() - (promptBudget == MAX_PROMPT_CHARS ? 3_600 : promptBudget / 4);
        for (UserEntry user : order) {
            int cost = JSON.toJson(userPrompt(user, currentActor)).length() + 1;
            if (used + cost > maxUser) continue;
            chosen.add(user);
            used += cost;
        }
        // Display in chronological order, not relevance order, so later corrections win.
        chosen.sort(Comparator.comparingInt(state.users()::indexOf));
        for (UserEntry user : chosen) text.append(JSON.toJson(userPrompt(user, currentActor))).append('\n');

        List<Receipt> receiptOrder = new ArrayList<>(state.receipts());
        Collections.reverse(receiptOrder);
        receiptOrder.sort(Comparator.comparingInt((Receipt r) -> overlap(queryTerms, r.target())).reversed());
        Set<String> shown = new LinkedHashSet<>();
        List<Receipt> display = new ArrayList<>();
        int length = text.length();
        // Keep the newest receipt for each path/operation, even if a repeated read dominated history.
        for (Receipt receipt : receiptOrder) {
            if (!shown.add(receipt.target() + "\n" + receipt.tool())) continue;
            int cost = JSON.toJson(receipt).length() + 1;
            if (length + cost + footer.length() > promptBudget) continue;
            display.add(receipt);
            length += cost;
        }
        display.sort(Comparator.comparingInt(state.receipts()::indexOf));
        for (Receipt receipt : display) text.append(JSON.toJson(receipt)).append('\n');
        return text.append(footer).toString();
    }

    /**
     * A compact, separate continuity brief built directly from recorded user messages.
     * It intentionally quotes them rather than summarizing with another model.
     * Categories are retrieval hints, never declarations of currently valid obligations.
     */
    private static Set<UserEntry> renderMission(List<UserEntry> users, String actor, StringBuilder out) {
        UserEntry origin = missionOrigin(users);
        if (origin == null) return Set.of();
        String header = "[Mission continuity: retained user-authored excerpts, in chronological order. "
                + "The origin describes the starting point, not necessarily today's goal. "
                + "Later excerpts may revise earlier ones; the current request takes precedence. "
                + "Categories are retrieval hints, not confirmed current requirements. "
                + "PreviousTaskStatus describes execution, not whether an idea is complete. "
                + "If an unfinished request is relevant, check current state before continuing.]\\n";
        String footer = "[End mission continuity]\\n";
        int remaining = MISSION_PROMPT_CHARS - header.length() - footer.length();
        LinkedHashMap<UserEntry, String> candidates = new LinkedHashMap<>();
        candidates.put(origin, "starting_user_intent");
        List<UserEntry> reversed = new ArrayList<>(users);
        Collections.reverse(reversed);
        // Always include the most recent substantive direction, even for an unrelated query.
        reversed.stream().filter(u -> !lowSignal(u)).findFirst()
                .ifPresent(u -> candidates.putIfAbsent(u, "latest_user_direction"));
        // Revisions precede older instructions in the selection budget, so a correction
        // cannot be hidden behind a large older requirement just because terms match.
        for (UserEntry u : reversed) if (REVISION.matcher(u.text()).find()) candidates.putIfAbsent(u, "possible_revision");
        for (UserEntry u : reversed) if (REQUIREMENT.matcher(u.text()).find()) candidates.putIfAbsent(u, "possible_requirement_or_decision");
        for (UserEntry u : reversed) if (FOLLOW_UP.matcher(u.text()).find()) candidates.putIfAbsent(u, "possible_future_step");
        for (UserEntry u : reversed) if (!lowSignal(u) && potentiallyUnfinished(u)) candidates.putIfAbsent(u, "previous_run_not_successfully_finished");
        Map<UserEntry, String> selected = new LinkedHashMap<>();
        Set<UserEntry> complete = new HashSet<>();
        for (var candidate : candidates.entrySet()) {
            UserEntry entry = candidate.getKey();
            int limit = entry == origin ? 900 : 520;
            JsonObject item = userPrompt(entry, actor);
            item.addProperty("continuityRole", candidate.getValue());
            boolean clipped = entry.text().length() > limit;
            if (clipped) item.addProperty("text", bounded(entry.text(), limit) + " [continuity excerpt clipped]");
            String encoded = JSON.toJson(item) + '\n';
            // JSON escaping can consume several times the character count.
            while (encoded.length() > remaining && limit > 100) {
                limit /= 2;
                clipped = true;
                item.addProperty("text", bounded(entry.text(), limit) + " [continuity excerpt clipped]");
                encoded = JSON.toJson(item) + '\n';
            }
            if (encoded.length() > remaining) continue;
            remaining -= encoded.length();
            selected.put(entry, encoded);
            if (!clipped) complete.add(entry);
        }
        // Original ordering exposes supersession without inferring which two natural
        // language requests are logically contradictory.
        out.append(header);
        for (UserEntry entry : users) {
            String encoded = selected.get(entry);
            if (encoded != null) out.append(encoded);
        }
        out.append(footer);
        return complete;
    }

    private static JsonObject userPrompt(UserEntry user, String currentActor) {
        JsonObject visible = new JsonObject();
        visible.addProperty("kind", "historical_admin_request");
        visible.addProperty("acceptedAt", user.acceptedAt());
        visible.addProperty("author", user.actor().isBlank() || currentActor == null || currentActor.isBlank()
                ? "unknown" : user.actor().equals(currentActor) ? "same_admin" : "another_admin_in_same_session");
        visible.addProperty("text", user.text());
        visible.addProperty("previousTaskStatus", user.terminal());
        return visible;
    }

    /** Called only for a tool actually dispatched by ReAct. No full result, arguments, or model claims. */
    static Receipt fileReceipt(String task, String tool, String target, JsonObject result, boolean success, Instant at) {
        if (!FILE_TOOLS.contains(tool) || result == null) return null;
        String rawPath = tool.equals("delete_file") ? value(result, "deleted_path") : value(result, "path");
        String path = safePath(rawPath.isBlank() ? target : rawPath);
        if (path.isBlank()) return null;
        String version = validVersion(value(result, "version"));
        boolean committed = flag(result, "write_committed");
        String outcome = tool.equals("read_config") && success ? "read_observed"
                : tool.equals("delete_file") && success ? "deleted_at_that_time"
                : committed ? "file_write_committed"
                : flag(result, "outcome_unknown") ? "outcome_unknown"
                : success ? "tool_reported_success_unverified" : "attempt_failed";
        String reload = safeReload(value(result, "reload_status"));
        if (flag(result, "reload_verified") && reload.isBlank()) reload = "RELOAD_REPORTED";
        return new Receipt(at.toString(), bounded(task, 72), tool, path, outcome, version, reload);
    }

    private static boolean flag(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isBoolean() && o.get(k).getAsBoolean();
    }
    private static String value(JsonObject o, String k) {
        if (o == null || !o.has(k) || !o.get(k).isJsonPrimitive() || !o.get(k).getAsJsonPrimitive().isString()) return "";
        return o.get(k).getAsString();
    }
    private static String validVersion(String v) { return v != null && FILE_VERSION.matcher(v).matches() ? v : ""; }
    private static String safeReload(String s) { return s != null && s.matches("[A-Z_]{1,60}") ? s : ""; }
    private static String safePath(String p) {
        if (p == null || p.isBlank() || p.length() > 256 || p.contains(":") || p.startsWith("/") || p.startsWith("\\")
                || p.chars().anyMatch(Character::isISOControl) || SECRET.matcher(p).find()) return "";
        try {
            Path normalized = Path.of(p).normalize();
            if (normalized.isAbsolute() || normalized.startsWith("..")) return "";
            return normalized.toString().replace(java.io.File.separatorChar, '/');
        } catch (RuntimeException ex) { return ""; }
    }
    private static String safeTag(String value) {
        return bounded(value == null ? "" : value.replaceAll("[\\p{Cntrl}]", ""), 180);
    }
    private static String bounded(String text, int limit) {
        if (text == null) return "";
        if (text.length() <= limit) return text;
        int end = Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
        return text.substring(0, end);
    }
    private static String safeUserText(String text) {
        if (text == null) return "";
        if (text.contains("-----BEGIN") && text.contains("PRIVATE KEY-----")) return "[historical message omitted: contained private key]";
        String redacted = SECRET.matcher(text).replaceAll("[credential omitted]");
        if (redacted.length() > MAX_USER_CHARS) return bounded(redacted, MAX_USER_CHARS - 30) + " [excerpt clipped]";
        return redacted;
    }
    private static String fileName(String id) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(id.getBytes(StandardCharsets.UTF_8))) + ".json";
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
    private static Set<String> terms(String s) {
        Set<String> words = new HashSet<>();
        var m = TERMS.matcher(s == null ? "" : s.toLowerCase(Locale.ROOT));
        while (m.find() && words.size() < 128) words.add(m.group());
        return words;
    }
    private static int overlap(Set<String> query, String candidate) {
        int n = 0;
        for (String t : terms(candidate)) if (query.contains(t)) n++;
        return n;
    }
}
