package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-task guard. Never treats a successful dispatch, failed mutation, or LLM text as
 * proof that an external change actually worked. All state is task-local and synchronized;
 * callers may use this from parallel read-only workers and a serial mutation runner.
 */
public final class ReActProgressGuard {
    private static final int WINDOW = 24;
    private static final int MAX_TRACKED_SIGNATURES = 256;
    private static final int MAX_SAME_FAILED_MUTATION = 2;
    private static final int MAX_FAILED_MUTATIONS = 6;
    private static final int MAX_READ_NO_PROGRESS = 8;
    private static final int MAX_IDENTICAL_REPEATS = 4;
    private static final int MAX_NO_PROGRESS_DEBT = 12;
    private static final int MAX_READ_RECEIPTS = 4096;
    private static final int MAX_LOG_FACTS = 8192;
    // Timestamp changes alone are not new diagnostic evidence. Preserve the message,
    // component, exception, numeric values and stack trace content.
    private static final Pattern LOG_TIME_PREFIX = Pattern.compile(
            "^(?:\\d{4}-\\d{2}-\\d{2}[ T])?(?:\\[?\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d{1,9})?\\]?\\s*)");
    private static final Set<String> FILE_WRITES = Set.of("write_config", "edit_file", "patch_yaml_config", "rollback_file");
    private static final Set<String> READ_TOOLS = Set.of("read_config", "list_directory", "grep_files", "search_files", "get_server_logs", "get_server_stats", "inspect_archive", "load_skill", "find_skills", "search_docs", "open_docs", "web_search", "web_open", "web_fetch", "validate_artifact", "list_plugin_jars", "list_jar_classes", "inspect_jar_class", "discover_tools", "inspect_ei_access");
    private static final Set<String> MUTATING_TOOLS = Set.of("write_config", "edit_file", "patch_yaml_config", "rollback_file", "delete_file", "save_skill", "execute_command", "player_action", "developer_feedback", "send_discord_message", "discord_send_message", "discord_edit_message", "discord_delete_message", "discord_create_poll", "discord_add_reaction");
    private static final Set<String> VOLATILE_RESULT_KEYS = Set.of("duration_ms", "elapsed_ms", "timestamp", "request_id", "task_id", "tool_call_id", "loop_warning", "progress_hint", "action_hint", "log_hint", "backup_file", "backup_id");
    private static final Pattern UNKNOWN_STATUS = Pattern.compile("(?i)(?:unknown|uncertain|indeterminate|ambiguous|timed[_ -]?out|timeout|may[_ -]?have[_ -]?executed)");
    private static final Pattern UNCERTAIN_ERROR = Pattern.compile("(?iuU)(?:outcome.{0,30}(?:unknown|uncertain)|unknown.{0,30}outcome|may have executed|timeout|timed out|таймаут|истекло время|исход.{0,20}неизвест|результат.{0,20}неизвест)");
    private static final Pattern KNOWN_NOT_RUN = Pattern.compile("(?i)(?:not[_ -]?started|not[_ -]?dispatched|cancelled[_ -]?before|canceled[_ -]?before|definitely[_ -]?not[_ -]?executed|rejected[_ -]?before)");
    private static final Pattern RELOAD_COMMAND = Pattern.compile("(?iuU)(?:^|\\s)(?:reload|restart|перезагруз\\p{L}*)(?:\\s|$)");
    private static final Pattern NEGATED_PREFIX = Pattern.compile("(?iuU)(?:\\b(?:not|never|cannot|could not|did not|didn't|haven't|hasn't|no longer|не|не удалось|не смог\\p{L}*|без)\\s*(?:\\p{L}+\\s+){0,2})$");
    // Explicit negative passive lists: "Nothing on the server was edited or reloaded".
    // Limit this to a fixed subject and action verbs, never consume a new positive subject.
    private static final String NEGATIVE_PASSIVE_ACTION = "(?:read|written|edited|changed|modified|created|deleted|removed|restored|reloaded|restarted|executed|tested)";
    private static final Pattern NEGATIVE_PASSIVE_LIST = Pattern.compile("(?iuU)\\b(?:nothing(?: on the server)?|no (?:files?|configs?|configurations?|scripts?|plugins?|commands?))\\s+(?:was|were|has been|have been)\\s+" + NEGATIVE_PASSIVE_ACTION + "(?:\\s*(?:,\\s*(?:(?:or|and)\\s+)?|(?:or|and)\\s+)" + NEGATIVE_PASSIVE_ACTION + ")*\\b");
    private static final Pattern HYPOTHETICAL_PREFIX = Pattern.compile("(?iuU)(?:^|[.!?;\\n])\\s*(?:if|when|assuming|suppose|for example|example|если|когда|предположим|например|допустим)\\b[^.!?;\\n]*$");
    private static final String ARTIFACT = "(?:файл\\p{L}*|конфиг\\p{L}*|конфигурац\\p{L}*|скрипт\\p{L}*|плагин\\p{L}*|сервер\\p{L}*|скилл\\p{L}*|настройк\\p{L}*|правил\\p{L}*|прав\\p{L}*|баг\\p{L}*|ошибк\\p{L}*|проблем\\p{L}*|изменени\\p{L}*|file\\b|config(?:uration)?\\b|script\\b|plugin\\b|server\\b|skill\\b|settings?\\b|rule\\b|permission\\b|bug\\b|issue\\b|problem\\b|changes?\\b|[\\w.-]+\\.(?:yml|yaml|json|sk|dsc|properties|toml))";
    private static final String CREATE_VERB = "(?:создал[аи]?|создан[аоы]?|created|added)";
    private static final String WRITE_VERB = "(?:изменил[аи]?|исправил[аи]?|записал[аи]?|обновил[аи]?|починил[аи]?|вн[её]с(?:ла|ли)?|измен[её]н[аоы]?|исправлен[аоы]?|записан[аоы]?|обновл[её]н[аоы]?|починен[аоы]?|fixed|updated|changed|wrote|written|patched|modified|applied|repaired)";
    private static final String DELETE_VERB = "(?:удалил[аи]?|удал[её]н[аоы]?|deleted|removed)";
    private static final String RESTORE_VERB = "(?:восстановил[аи]?|откатил[аи]?|восстановлен[аоы]?|откачен[аоы]?|restored|rolled back)";
    // Creation of a new file is not addition of a value, a rule, or a backup.
    private static final String CREATED_ARTIFACT = "(?:файл\\p{L}*|конфиг\\p{L}*|скрипт\\p{L}*|плагин\\p{L}*|скилл\\p{L}*|file\\b|config(?:uration)?\\b|script\\b|plugin\\b|skill\\b|[\\w.-]+\\.(?:yml|yaml|json|sk|dsc|properties|toml)(?![\\p{L}\\p{N}_.-]))";
    private static final Pattern CREATE_CLAIM = fileObjectClaim(CREATE_VERB);
    private static final Pattern WRITE_CLAIM = claim(WRITE_VERB);
    private static final Pattern SHORT_ACTION_CLAIM = Pattern.compile("(?iuU)(?:^|[.!?;\\n])\\s*(?:готово[,! ]*|done[,! ]*)?\\s*(?:я\\s+|i\\s+)?(?:вс[её]\\s+)?(?:исправил[аи]?|исправлено|починил[аи]?|починено|fixed it|fixed|вн[её]с(?:ла|ли)? изменения)(?=\\s*[.!?;\\n]|\\s*$)");
    private static final Pattern DELETE_CLAIM = fileObjectClaim(DELETE_VERB);
    private static final Pattern RESTORE_CLAIM = fileObjectClaim(RESTORE_VERB);
    private static final Pattern RELOAD_CLAIM = Pattern.compile("(?iuU)(?:\\b(?:я\\s+)?(?:перезагрузил[аи]?|перезапустил[аи]?|reloaded|restarted)\\b|\\b(?:плагин\\p{L}*|сервер\\p{L}*|конфигурац\\p{L}*|plugin|server|configuration)\\s+(?:(?:был[ао]?|was|has been|успешно|successfully)\\s+){0,3}(?:перезагружен[аоы]?|перезапущен[аоы]?|reloaded|restarted)\\b|\\b(?:перезагрузка|reload)\\s+(?:прошла успешно|успешна|successful|succeeded)\\b)");
    private static final Pattern CONFIG_RELOAD_CLAIM=Pattern.compile("(?iuU)\\b(?:(?:reloaded|перезагрузил[аи]?)\\s+(?:the\\s+)?(?:plugin\\s+)?(?:config(?:uration)?|конфиг(?:урацию)?)|(?:config(?:uration)?|конфиг(?:урация)?)\\s+(?:(?:was|has been|successfully|успешно)\\s+){0,3}(?:reloaded|перезагружен[ао]?))\\b");
    private static final Pattern NAMED_PLUGIN_RELOAD_CLAIM = Pattern.compile("(?iuU)\\b(?:EI|ExecutableItems|Skript|Denizen)\\s+(?:(?:был[аио]?|was|has been|успешно|successfully)\\s+){0,3}(?:перезагружен[аоы]?|reloaded)\\b");
    private static final Pattern SCOPED_PLUGIN_RELOAD_CLAIM = Pattern.compile("(?iuU)\\b(?:(EI|ExecutableItems|Skript|Denizen)\\s+(?:(?:был[аио]?|was|has been|успешно|successfully)\\s+){0,3}(?:перезагружен[аоы]?|reloaded)|(?:перезагрузил[аи]?|reloaded)\\s+(?:(?:the|plugin|плагин)\\s+){0,2}(EI|ExecutableItems|Skript|Denizen))\\b");
    private static final Pattern EXPLICIT_ACTION = Pattern.compile("(?iuU)^\\s*(?:(?:please|now|пожалуйста|сейчас|теперь)\\s*[, ]*?){0,3}(?:implement|create|write|создай|запиши|реализуй|сделай)\\s+");
    private static final Pattern EXPLICIT_COMMAND = Pattern.compile("(?iuU)(?<![\\p{L}\\p{N}_./-])/([a-z0-9_-]+)(?![\\p{L}\\p{N}_./-])");
    private static final Pattern NONEXECUTION_REQUEST = Pattern.compile("(?iuU)\\b(?:example|concept|brainstorm|explain|how to|sample|proposal|пример\\p{L}*|концепт\\p{L}*|иде\\p{L}*|объясни|расскажи|покажи|наброс\\p{L}*)\\b|(?:без\\s+(?:записи|изменений)|не\\s+(?:создавай|записывай|меняй|применяй)|в\\s+(?:чат[е]?|сообщени\\p{L}*)|in\\s+(?:the\\s+)?(?:chat|message)|do\\s+not\\s+(?:write|change|apply))");
    private static final Pattern VERIFIED_CLAIM = Pattern.compile("(?iuU)(?:\\b(?:проверил[аи]?|проверено)\\b.{0,22}(?:вс[её]|исправление|изменени\\p{L}*|что).{0,35}(?:работает|работают|исправлен\\p{L}*|успешно)|\\b(?:verified|tested)\\b.{0,35}(?:works|working|fixed|successfully)|\\b(?:ошибка|проблема)\\s+(?:полностью\\s+)?устранена\\b|\\b(?:all issues|the issue|the problem)\\s+(?:is|are|has been|have been)\\s+(?:fully\\s+)?resolved\\b)");

    public record Decision(boolean stop, boolean block, String reason, int repeatCount, int noProgressCount) {
        public boolean hasHint() { return reason != null && !reason.isBlank(); }
    }

    public record CompletionCheck(boolean supported, String reason) {}

    private enum Evidence { MUTATION, WRITE, CREATE, DELETE, RESTORE, RELOAD, CONFIG_RELOAD, VERIFIED, READ, SEARCH }
    private record Entry(String signature, String fingerprint, boolean read) {}
    private record Failure(String scope, int count, boolean notExecuted, String effect) {}
    private final Deque<Entry> history = new ArrayDeque<>();
    private final Map<String, Failure> failedMutations = new LinkedHashMap<>();
    private final Map<String, String> unknownMutations = new HashMap<>();
    private final Set<String> reportedReloadPlugins = new java.util.HashSet<>();
    private final Set<String> reportedSkriptScripts = new java.util.HashSet<>();
    private final Set<String> committedFiles = new java.util.HashSet<>();
    private final Map<String, String> lastReadFingerprint = new LinkedHashMap<>();
    private final Map<String, Integer> epochReadReceipts = new LinkedHashMap<>();
    private final Set<String> epochLogFacts = new java.util.LinkedHashSet<>();
    private final Map<String, String> latestMutationReceipts = new LinkedHashMap<>();
    private int noProgressDebt;
    private String hardStopReason;
    private final EnumSet<Evidence> evidence = EnumSet.noneOf(Evidence.class);
    private final ArtifactVerificationLedger artifactVerification = new ArtifactVerificationLedger();
    // Current-task receipts only: never substitute success on an unrelated artifact.
    private final Map<String, EnumSet<Evidence>> fileEvidence = new LinkedHashMap<>();
    private final Map<String, Integer> deniedReadScopes = new LinkedHashMap<>();
    private final Set<String> progressReceipts = new java.util.LinkedHashSet<>();
    private int progressRevision;
    private static final Set<String> PATH_READS = Set.of("read_config", "validate_artifact", "list_directory", "search_files", "grep_files", "inspect_archive");
    private static final Set<String> SEARCH_TOOLS = Set.of("list_directory", "search_files", "grep_files", "inspect_archive", "find_skills", "search_docs", "web_search", "list_plugin_jars", "list_jar_classes");
    private static final Pattern FILE_REFERENCE = Pattern.compile("(?iuU)(?<![\\p{L}\\p{N}_./-])([\\p{L}\\p{N}_./\\\\-]+\\.(?:yml|yaml|json|sk|dsc|properties|toml|txt|md|csv|xml))(?![\\p{L}\\p{N}_/.-])");
    private static final Pattern READ_CLAIM = Pattern.compile("(?iuU)\\b(?:я\\s+)?(?:прочитал[а]?|перечитал[а]?|прочитала|перечитала|(?:i|we)\\s+(?:read|reread|inspected))\\b.{0,55}" + ARTIFACT);
    private static final Pattern SEARCH_CLAIM = Pattern.compile("(?iuU)\\b(?:я\\s+)?(?:поискал[а]?|обыскал[а]?|(?:i|we)\\s+searched)\\b.{0,55}" + ARTIFACT);
    private final Set<String> readAttempts = new java.util.HashSet<>();
    private static final Pattern EXPLICIT_READ_REQUEST = Pattern.compile("(?iuU)(?:^|[.!?;\\n])\\s*(?:(?:сейчас|теперь|пожалуйста|ещё раз|еще раз|заново|реально|now|please)\\s*[, ]*?){0,5}(?:прочитай|перечитай|прочти|read|reread)\\b");
    private static final Pattern PASSIVE_READ_CLAIM = Pattern.compile("(?iuU)(?:^|[.!?;\\n])\\s*(?:\\*\\*)?(?:прочитано(?:\\s+полностью)?|файл\\s+(?:полностью\\s+)?прочитан|file\\s+(?:was\\s+)?read)\\b");
    private static final Pattern REPORTED_TOOL_COUNT = Pattern.compile("(?iuU)\\b(?:Вызовов инструментов начато|tool calls started)\\s*:\\s*[1-9]\\d*");
    private static final Pattern EXPLICIT_INCOMPLETE = Pattern.compile("(?iuU)\\b(?:не считаю задачу выполненной|задача не выполнена|не удалось выполнить (?:задачу|запрос)|i (?:could not|couldn't|was unable to) complete (?:the|this) task|task (?:is )?incomplete)\\b");
    private int recordedCalls;
    private int noProgressReads;
    private int consecutiveFailedMutations;
    private int repeatedMutation;
    private String lastMutationPair;
    private boolean observedChangedRead;

    /** Block an exact unsafe retry, not a distinct call or a read that may verify the state. */
    public synchronized Decision beforeCall(String tool, JsonObject args) {
        if (hardStopReason != null)
            return decision(true, true, hardStopReason, MAX_IDENTICAL_REPEATS);
        if (PATH_READS.contains(kind(tool))) {
            String path = fileScope(args);
            if (!path.isEmpty() && deniedReadScopes.containsKey(path)) {
                int repeats = deniedReadScopes.merge(path, 1, Integer::sum);
                return decision(repeats >= 3, true, "Access to this exact path was denied earlier in this task. Choose an allowed directory; changing read tools or query cannot grant access.", repeats);
            }
        }
        if (!isMutation(tool, args)) return decision(false, false, "", 0);
        String signature = signature(tool, args);
        if (unknownMutations.containsKey(signature)) {
            return decision(false, true, "Исход предыдущего идентичного изменения неизвестен. Не повторяй его автоматически: сначала проверь состояние или сообщи администратору.", 1);
        }
        Failure f = failedMutations.get(signature);
        if (f != null && f.count() >= MAX_SAME_FAILED_MUTATION) {
            return decision(false, true, "Идентичное изменение дважды завершилось ошибкой. Сначала устрани причину, измени параметры или подведи честный итог.", f.count());
        }
        return decision(false, false, "", 0);
    }

    /** Record actual tool outcome before issuing another call. No tool execution happens here. */
    public synchronized Decision record(String tool, JsonObject args, JsonObject result, boolean success) {
        recordedCalls++;
        String name = kind(tool);
        if (name.equals("read_config")) {
            String path = fileScope(args);
            if (!path.isEmpty()) readAttempts.add(path);
        }
        JsonObject safeResult = result == null ? new JsonObject() : result;
        String sig = signature(name, args);
        String fingerprint = digest(normalize(safeResult, true).toString());
        String logFingerprint = semanticLogFingerprint(name, safeResult);
        boolean novelLogFact = false;
        if (logFingerprint != null) {
            for (JsonElement line : safeResult.getAsJsonArray("logs")) {
                if (line.isJsonPrimitive() && line.getAsJsonPrimitive().isString()) {
                    String fact = digest(logFile(args) + "\n" + logFact(line.getAsString()));
                    if (epochLogFacts.add(fact)) novelLogFact = true;
                    while (epochLogFacts.size() > MAX_LOG_FACTS)
                        epochLogFacts.remove(epochLogFacts.iterator().next());
                }
            }
        }
        boolean mutation = isMutation(name, args);
        boolean unknown = mutation && unknownOutcome(safeResult);
        boolean definiteSuccess = success && !unknown && !hasFalse(safeResult, "success");
        artifactVerification.record(name, args, safeResult, definiteSuccess);
        if (!mutation && PATH_READS.contains(name) && !definiteSuccess
                && Set.of("SecurityException", "ACCESS_DENIED", "FORBIDDEN_PATH").contains(text(safeResult, "error_code"))) {
            String path = fileScope(args);
            if (!path.isEmpty()) {
                deniedReadScopes.putIfAbsent(path, 0);
                trim(deniedReadScopes);
            }
        }
        if (definiteSuccess) {
            boolean meaningfulReceipt = logFingerprint == null || novelLogFact;
            String receiptKey = sig + ":" + (logFingerprint == null ? fingerprint : logFingerprint);
            if (meaningfulReceipt && progressReceipts.add(receiptKey)) {
                if (progressRevision < Integer.MAX_VALUE) progressRevision++;
                while (progressReceipts.size() > MAX_READ_RECEIPTS)
                    progressReceipts.remove(progressReceipts.iterator().next());
            }
            if (name.equals("read_config") || name.equals("load_skill")) {
                evidence.add(Evidence.READ);
                recordFileEvidence(args, safeResult, Evidence.READ);
            }
            if (SEARCH_TOOLS.contains(name)) evidence.add(Evidence.SEARCH);
        }
        if (mutation) {
            if (!definiteSuccess) {
                consecutiveFailedMutations++;
                if (unknown) unknownMutations.put(sig, scope(name, args));
                else {
                    Failure old = failedMutations.get(sig);
                    boolean notExecuted = definitelyNotExecuted(name, safeResult);
                    failedMutations.put(sig, new Failure(scope(name, args), old == null ? 1 : old.count() + 1,
                            notExecuted && (old == null || old.notExecuted()), effectKey(name, args)));
                    trim(failedMutations);
                }
                int repeats = addHistory(sig, fingerprint, false);
                boolean stop = consecutiveFailedMutations >= MAX_FAILED_MUTATIONS;
                if (stop) hardStopReason = "Repeated failed mutations: a verified result is still missing. Stop and report.";
                String reason = unknown
                        ? "Исход изменения неизвестен: не повторяй идентичное действие, сначала проверь состояние."
                        : "Изменение не выполнено. Измени стратегию или объясни причину, не повторяй те же параметры.";
                if (stop) reason = "Шесть изменений подряд не дали подтверждённого результата. Останови действия и подведи честный итог.";
                return decision(stop, false, reason, repeats);
            }
            consecutiveFailedMutations = 0;
            // Only a proven same-operation alternative can settle an explicit non-execution.
            // Neither unrelated edits on the same path nor mere command dispatch prove recovery.
            String effect = effectKey(name, args);
            if (!effect.isEmpty() && verifiedEffect(name, args, safeResult))
                failedMutations.entrySet().removeIf(x -> x.getValue().notExecuted()
                        && effect.equals(x.getValue().effect()));

            addEvidence(name, args, safeResult);
            String pair = sig + ":" + fingerprint;
            // Command dispatch is not verified change. Alternate reload/grep calls
            // must not open an endlessly fresh epoch. Only a new, substantive
            // successful mutation receipt can reset accumulated read debt.
            String previousMutation = latestMutationReceipts.put(sig, fingerprint);
            trim(latestMutationReceipts);
            boolean sameWithoutChangedRead = pair.equals(lastMutationPair) && !observedChangedRead;
            if (!sameWithoutChangedRead) repeatedMutation = 1;
            else repeatedMutation++;
            boolean actualChange = !(name.equals("execute_command") || name.equals("player_action")
                    || name.equals("plugin_control")) || explicitlyVerified(safeResult)
                    || reloadProof(name, args, safeResult) != null;
            actualChange &= !flag(safeResult, "unchanged") && !hasFalse(safeResult, "write_committed");
            if (actualChange && !fingerprint.equals(previousMutation)) {
                resetReadEpoch();
            } else if (sameWithoutChangedRead || fingerprint.equals(previousMutation)) {
                // Unique dispatches may be legitimate steps (large batch work).
                // They neither prove success nor erase prior investigative debt.
                noProgressDebt++;
            }
            lastMutationPair = pair;
            observedChangedRead = false;
            addHistory(sig, fingerprint, false);
            if (repeatedMutation >= MAX_IDENTICAL_REPEATS || noProgressDebt >= MAX_NO_PROGRESS_DEBT) {
                hardStopReason = "Repeated mutations/dispatches gave no new verified effect. Stop and report.";
                return decision(true, false, "Одно и то же изменение уже повторилось без нового наблюдаемого результата. Останови повтор и проверь состояние.", repeatedMutation);
            }
            if (repeatedMutation >= 2) {
                return decision(false, false, "Идентичное изменение уже было выполнено. Проверь результат вместо повторного действия.", repeatedMutation);
            }
            return decision(false, false, "", 1);
        }

        // The raw receipt stays available for evidence; the read-cycle receipt
        // strips log timestamps only for the loop detector. Ignore caller-selected
        // tail length when both calls contain the same diagnostic facts.
        String repeatSignature = logFingerprint == null ? sig : logSignature(args);
        String repeatFingerprint = logFingerprint == null ? fingerprint : logFingerprint;
        String prior = lastReadFingerprint.put(repeatSignature, repeatFingerprint);
        trim(lastReadFingerprint);
        boolean changed = prior != null && !prior.equals(repeatFingerprint);
        boolean changedEvidence = changed && (logFingerprint == null || novelLogFact);
        if (changedEvidence) {
            observedChangedRead = true;
            String prefix = repeatSignature + ":";
            epochReadReceipts.keySet().removeIf(receipt -> receipt.startsWith(prefix));
            history.removeIf(entry -> entry.read() && entry.signature().equals(repeatSignature));
        }
        int windowRepeats = addHistory(repeatSignature, repeatFingerprint, true);
        String key = repeatSignature + ":" + repeatFingerprint;
        int epochRepeats = epochReadReceipts.merge(key, 1, (old, one) -> Math.min(MAX_IDENTICAL_REPEATS, old + one));
        while (epochReadReceipts.size() > MAX_READ_RECEIPTS)
            epochReadReceipts.remove(epochReadReceipts.keySet().iterator().next());
        int repeats = Math.max(windowRepeats, epochRepeats);
        boolean noProgress = !definiteSuccess || repeats > 1 || (prior != null && !changed)
                || (logFingerprint != null && !novelLogFact);
        if (noProgress) { noProgressReads++; noProgressDebt++; }
        else { noProgressReads = 0; noProgressDebt = Math.max(0, noProgressDebt - 1); }
        if (definiteSuccess && explicitlyVerified(safeResult)) evidence.add(Evidence.VERIFIED);
        if (definiteSuccess && flag(safeResult, "reload_verified")) evidence.add(Evidence.RELOAD);
        if (hasUnchangedCycle()) {
            hardStopReason = "An unchanged sequence of read tools repeated. Stop and report.";
            return decision(true, false, "Повторяется цикл из нескольких вызовов с неизменными результатами. Подведи итог или назови конкретный блокер.", repeats);
        }
        if (repeats >= MAX_IDENTICAL_REPEATS || noProgressReads >= MAX_READ_NO_PROGRESS
                || noProgressDebt >= MAX_NO_PROGRESS_DEBT) {
            hardStopReason = "Repeated reads did not supply new facts. Stop and report.";
            return decision(true, false, "Исследование не приносит новых подтверждённых данных. Не перебирай пути и фильтры вслепую: подведи итог или назови блокер.", repeats);
        }
        if (repeats >= 2 || noProgressReads >= 3 || noProgressDebt >= 4) {
            return decision(false, false, "Результат не меняется или повторяются ошибки чтения. Используй другой подтверждённый путь исследования, не угадывай параметры.", repeats);
        }
        return decision(false, false, "", repeats);
    }

    /** Gate changed artifacts on a check of their latest committed version. */
    public synchronized CompletionCheck checkArtifactValidation() {
        var check = artifactVerification.check();
        return new CompletionCheck(check.supported(), check.reason());
    }

    public synchronized String artifactValidationSummary() { return artifactVerification.summary(); }

    /** Conservative completion check; pure advice, proposals and code examples pass untouched. */
    public synchronized CompletionCheck checkCompletion(String text) {
        if (text == null || text.isBlank()) return new CompletionCheck(true, "");
        String prose = text.replaceAll("(?s)```.*?(?:```|$)", " ");
        Matcher inline = Pattern.compile("`([^`\\n]+)`").matcher(prose);
        StringBuffer clean = new StringBuffer();
        while (inline.find()) {
            String literal = inline.group(1).trim();
            inline.appendReplacement(clean, Matcher.quoteReplacement(FILE_REFERENCE.matcher(literal).matches() ? literal : " "));
        }
        inline.appendTail(clean);
        prose = NEGATIVE_PASSIVE_LIST.matcher(clean.toString()).replaceAll(" ");
        if (recordedCalls == 0 && REPORTED_TOOL_COUNT.matcher(prose).find()) return unsupported("tool execution count from an earlier task");
        boolean reloadClaim = asserted(RELOAD_CLAIM, prose) || asserted(NAMED_PLUGIN_RELOAD_CLAIM, prose);
        boolean actionClaim = asserted(CREATE_CLAIM, prose) || asserted(WRITE_CLAIM, prose)
                || asserted(SHORT_ACTION_CLAIM, prose) || reloadClaim
                || asserted(DELETE_CLAIM, prose) || asserted(RESTORE_CLAIM, prose) || asserted(VERIFIED_CLAIM, prose);
        boolean admitsUnresolved = Pattern.compile("(?iuU)(?:не удалось|не выполнен|не подтверж|неизвест|не провер|ошибка|failed|unknown|not verified|not executed)").matcher(prose).find();
        if (hasUnresolvedMutations() && actionClaim && !admitsUnresolved) return unsupported("полное завершение при оставшихся неподтверждённых мутациях");
        if ((asserted(READ_CLAIM, prose) || asserted(PASSIVE_READ_CLAIM, prose)) && !evidence.contains(Evidence.READ)) return unsupported("fresh file read");
        if (asserted(SEARCH_CLAIM, prose) && !evidence.contains(Evidence.SEARCH)) return unsupported("fresh search");
        CompletionCheck scoped = checkNamedFiles(prose);
        if (!scoped.supported()) return scoped;
        if (asserted(CREATE_CLAIM, prose) && !evidence.contains(Evidence.CREATE)) return unsupported("создание файла/артефакта");
        if (asserted(DELETE_CLAIM, prose) && !evidence.contains(Evidence.DELETE)) return unsupported("удаление файла/артефакта");
        if (asserted(RESTORE_CLAIM, prose) && !evidence.contains(Evidence.RESTORE)) return unsupported("восстановление файла/артефакта");
        if ((asserted(WRITE_CLAIM, prose) || asserted(SHORT_ACTION_CLAIM, prose)) && !evidence.contains(Evidence.WRITE) && !evidence.contains(Evidence.MUTATION)) return unsupported("изменение или исправление");
        CompletionCheck reloadScope = checkReloadScope(prose);
        if (!reloadScope.supported()) return reloadScope;
        if(reloadClaim&&!evidence.contains(Evidence.RELOAD)){
            String remaining=CONFIG_RELOAD_CLAIM.matcher(prose).replaceAll(" ");
            if(!evidence.contains(Evidence.CONFIG_RELOAD)||!asserted(CONFIG_RELOAD_CLAIM,prose)
                    ||asserted(RELOAD_CLAIM,remaining)||asserted(NAMED_PLUGIN_RELOAD_CLAIM,remaining))return unsupported("подтверждённая перезагрузка");
        }
        if (asserted(VERIFIED_CLAIM, prose) && !evidence.contains(Evidence.VERIFIED)) return unsupported("проверка работоспособности/устранения проблемы");
        return new CompletionCheck(true, "");
    }

    /**
     * A direct request to read one concrete file must produce at least a real
     * current-task read attempt. A failed attempt can still ground an honest
     * not-found/access-denied answer, not a successful fresh-read claim.
     * Do not infer this obligation for open-ended advice, multiple files or
     * implicit references such as "that config from yesterday".
     */
    public synchronized CompletionCheck checkRequestedRead(String userQuery) {
        if (userQuery == null || !EXPLICIT_READ_REQUEST.matcher(userQuery).find()) return new CompletionCheck(true, "");
        String prose = userQuery.replaceAll("\\.(?=\\s|$)", " ");
        Matcher refs = FILE_REFERENCE.matcher(prose);
        Set<String> names = new java.util.LinkedHashSet<>();
        while (refs.find()) names.add(normalizePath(refs.group(1)));
        if (names.size() != 1) return new CompletionCheck(true, "");
        String required = names.iterator().next();
        boolean attempted = readAttempts.stream().anyMatch(path -> path.equals(required) ||
                (!required.contains("/") && path.endsWith("/" + required)));
        return attempted ? new CompletionCheck(true, "") : unsupported("explicitly requested current read of " + required);
    }

    /**
     * A narrow admission check for an unambiguous direct request to create/write
     * an explicitly named artifact or implement one exact slash command.
     * Open-ended creativity, advice and requests to show code are not obligations.
     * A receipt proves relevant execution, not the requested gameplay behavior.
     */
    public synchronized CompletionCheck checkRequestedAction(String userQuery) {
        if (userQuery == null || !EXPLICIT_ACTION.matcher(userQuery).find()
                || NONEXECUTION_REQUEST.matcher(userQuery).find()) return new CompletionCheck(true, "");
        Set<String> files = new java.util.LinkedHashSet<>();
        Matcher refs = FILE_REFERENCE.matcher(userQuery);
        while (refs.find()) files.add(normalizePath(refs.group(1)));
        if (files.size() == 1) {
            String required = files.iterator().next();
            boolean committed = committedFiles.stream().anyMatch(path -> path.equals(required)
                    || (!required.contains("/") && path.endsWith("/" + required)));
            return committed ? new CompletionCheck(true, "") : unsupported("explicitly requested write of " + required);
        }
        // Do not infer completion obligations for vague or multi-artifact proposals.
        if (!files.isEmpty()) return new CompletionCheck(true, "");
        Set<String> commands = new java.util.LinkedHashSet<>();
        Matcher command = EXPLICIT_COMMAND.matcher(userQuery);
        while (command.find()) commands.add(command.group(1).toLowerCase(Locale.ROOT));
        if (commands.size() != 1) return new CompletionCheck(true, "");
        String required = commands.iterator().next();
        // A slash command may be implemented by arbitrary plugins/languages. Check
        // only that actual scoped work occurred, never guess semantics from source
        // syntax or treat an unrelated marker as a functional test.
        return !committedFiles.isEmpty() || evidence.contains(Evidence.VERIFIED) ? new CompletionCheck(true, "")
                : unsupported("explicitly requested implementation of /" + required);
    }

    /** A task explicitly reported incomplete is not a successful terminal run. */
    public static boolean explicitlyIncomplete(String text) {
        return text != null && EXPLICIT_INCOMPLETE.matcher(text.replaceAll("(?s)```.*?(?:```|$)", " ")).find();
    }

    /** Version counter advances on distinct successful tool receipts, not prose or retries. */
    public synchronized int progressVersion() { return progressRevision; }

    private CompletionCheck checkNamedFiles(String prose) {
        // Only check claims within a clause naming one concrete file. Ambiguous multi-file
        // lists remain unverified by this heuristic; never infer a path from a model story.
        for (String clause : prose.split("(?<=\\s)[;\\n]|[!?\\n;]|\\.(?=\\s|$)")) {
            Matcher refs = FILE_REFERENCE.matcher(clause);
            java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
            while (refs.find()) names.add(normalizePath(refs.group(1)));
            if (names.size() != 1) continue;
            String name = names.iterator().next();
            for (var entry : Map.of(Evidence.CREATE, CREATE_CLAIM, Evidence.WRITE, WRITE_CLAIM,
                    Evidence.DELETE, DELETE_CLAIM, Evidence.RESTORE, RESTORE_CLAIM, Evidence.READ, READ_CLAIM).entrySet()) {
                if (!asserted(entry.getValue(), clause)) continue;
                List<EnumSet<Evidence>> matching = fileEvidence.entrySet().stream()
                        .filter(e -> e.getKey().equals(name) || (!name.contains("/") && e.getKey().endsWith("/" + name)))
                        .map(Map.Entry::getValue).toList();
                if (matching.size() != 1 || !matching.getFirst().contains(entry.getKey()))
                    return unsupported(entry.getKey().name() + " for " + name);
            }
        }
        return new CompletionCheck(true, "");
    }

    private CompletionCheck checkReloadScope(String prose) {
        Matcher claim = SCOPED_PLUGIN_RELOAD_CLAIM.matcher(prose);
        while (claim.find()) {
            if (!assertedMatch(claim, prose)) continue;
            String plugin = pluginKey(claim.group(1) != null ? claim.group(1) : claim.group(2));
            if (!reportedReloadPlugins.contains(plugin))
                return unsupported("подтверждённая перезагрузка " + plugin);
        }
        for (String clause : prose.split("(?<=\\s)[;\\n]|[!?\\n;]|\\.(?=\\s|$)")) {
            if (!asserted(RELOAD_CLAIM, clause) && !asserted(NAMED_PLUGIN_RELOAD_CLAIM, clause)) continue;
            Matcher refs = FILE_REFERENCE.matcher(clause);
            while (refs.find()) {
                String path = normalizePath(refs.group(1)), lower = path.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".sk")) {
                    String basename = path.substring(path.lastIndexOf('/') + 1);
                    List<String> matching = fileEvidence.keySet().stream()
                            .filter(p -> p.equals(basename) || p.endsWith("/" + basename)).toList();
                    if (!reportedSkriptScripts.contains(basename) || matching.size() > 1
                            || path.contains("/") && (matching.size() != 1 || !matching.getFirst().equals(path)))
                        return unsupported("named Skript reload for " + path);
                } else if (lower.endsWith(".dsc") && !reportedReloadPlugins.contains("denizen")) {
                    return unsupported("Denizen reload for " + path);
                }
            }
        }
        return new CompletionCheck(true, "");
    }

    private static String pluginKey(String plugin) {
        String lower = plugin.toLowerCase(Locale.ROOT);
        return lower.equals("ei") || lower.equals("executableitems") ? "executableitems" : lower;
    }

    private record ReloadProof(String plugin, String target) {}

    /** Exact typed plugin report, not a command guessed from expected_output or prose. */
    private static ReloadProof reloadProof(String name, JsonObject args, JsonObject result) {
        if ((!name.equals("execute_command") && !FILE_WRITES.contains(name))
                || !flag(result, "reload_verified") || text(result, "reload_receipt").isBlank()) return null;
        String key = name.equals("execute_command") ? "command" : "reload_command";
        String command = text(result, key), submitted = text(args, key);
        if (command.isBlank()) command = submitted;
        // A receipt for an unrelated submitted command must not confer authority.
        if (command.isBlank() || submitted.isBlank() || !canonicalCommand(command).equals(canonicalCommand(submitted))) return null;
        String status = text(result, name.equals("execute_command") ? "verification_status" : "reload_status");
        if (status.equals("EXECUTABLEITEMS_RELOAD_REPORTED") && canonicalCommand(command).matches("(?i)(?:executableitems:)?(?:ei|executableitems)\\s+reload"))
            return new ReloadProof("executableitems", "");
        if (status.equals("DENIZEN_SCRIPTS_RELOAD_REPORTED") && org.vaylorm.mattikagent.tools.NamedReload.denizenScripts(command))
            return new ReloadProof("denizen", "");
        String target = org.vaylorm.mattikagent.tools.NamedReload.skriptBasename(command);
        if (status.equals("NAMED_SKRIPT_RELOAD_REPORTED") && !target.isBlank()) return new ReloadProof("skript", target);
        return null;
    }

    private static String canonicalCommand(String command) {
        String cmd = command.strip();
        if (cmd.startsWith("/")) cmd = cmd.substring(1).strip();
        return cmd;
    }

    private void recordFileEvidence(JsonObject args, JsonObject result, Evidence receipt) {
        String path = normalizePath(text(result, "path"));
        if (path.isEmpty()) path = fileScope(args);
        if (path.isEmpty()) return;
        EnumSet<Evidence> receipts = fileEvidence.computeIfAbsent(path, k -> EnumSet.noneOf(Evidence.class));
        if (receipt == Evidence.DELETE) receipts.clear();
        else if (receipt == Evidence.WRITE || receipt == Evidence.CREATE || receipt == Evidence.RESTORE) receipts.remove(Evidence.DELETE);
        receipts.add(receipt);
        trim(fileEvidence);
    }

    private static String fileScope(JsonObject args) {
        for (String key : List.of("archive_path", "archivePath", "archive", "path", "file_path", "file")) {
            String v = text(args, key);
            if (!v.isBlank()) return normalizePath(v);
        }
        return "";
    }

    private static String normalizePath(String value) {
        if (value.isBlank()) return "";
        // Match native filesystem semantics, not an imaginary case-insensitive server.
        try { return java.nio.file.Path.of(value).normalize().toString().replace('\\', '/'); }
        catch (RuntimeException invalid) { return value; }
    }

    public synchronized boolean hasUnresolvedMutations() {
        return !unknownMutations.isEmpty() || !failedMutations.isEmpty();
    }

    public synchronized boolean hasUnknownMutations() { return !unknownMutations.isEmpty(); }
    public synchronized boolean hasFailedMutations() { return !failedMutations.isEmpty(); }

    public synchronized String unresolvedMutationNotice() {
        return "Неподтверждённые операции: " + unknownMutations.size() + " с неизвестным исходом, "
                + failedMutations.size() + " с зарегистрированной ошибкой. Полное выполнение задачи не подтверждено.";
    }

    private static CompletionCheck unsupported(String claim) {
        return new CompletionCheck(false, "Финальный ответ заявляет «" + claim + "», но нет подтверждающего результата инструмента. Укажи только фактически выполненные и проверенные действия; непроверенное обозначь как непроверенное.");
    }

    private void addEvidence(String name, JsonObject args, JsonObject result) {
        // Arbitrary command dispatch/RCON output does not certify semantic success.
        boolean dispatchOnly = name.equals("execute_command") || name.equals("player_action") || (name.equals("plugin_control") && isConfigReload(args));
        if (!dispatchOnly || explicitlyVerified(result)) evidence.add(Evidence.MUTATION);
        if (FILE_WRITES.contains(name)) {
            evidence.add(Evidence.WRITE);
            recordFileEvidence(args, result, Evidence.WRITE);
        }
        if (name.equals("save_skill") && flag(result, "write_committed")) evidence.add(Evidence.WRITE);
        if (name.equals("write_config") && (flag(result, "created") || flag(result, "created_file"))) {
            evidence.add(Evidence.CREATE);
            recordFileEvidence(args, result, Evidence.CREATE);
        }
        if (name.equals("save_skill") && (flag(result, "created") || flag(result, "created_file"))) evidence.add(Evidence.CREATE);
        if (name.equals("delete_file")) {
            String deleted = normalizePath(text(result, "deleted_path"));
            if (deleted.equals(fileScope(args))) committedFiles.remove(deleted);
            evidence.add(Evidence.DELETE);
            recordFileEvidence(args, result, Evidence.DELETE);
        }
        if (name.equals("rollback_file")) {
            evidence.add(Evidence.RESTORE);
            recordFileEvidence(args, result, Evidence.RESTORE);
        }
        ReloadProof reload = reloadProof(name, args, result);
        if (reload != null) {
            evidence.add(Evidence.RELOAD);
            reportedReloadPlugins.add(reload.plugin());
            if (!reload.target().isBlank()) reportedSkriptScripts.add(reload.target());
        }
        if (FILE_WRITES.contains(name) && flag(result, "write_committed")) {
            String path = normalizePath(text(result, "path"));
            if (!path.isBlank() && path.equals(fileScope(args))) {
                committedFiles.add(path);
            }
        }
        if(name.equals("plugin_control")&&isConfigReload(args)&&flag(result,"config_reload_executed")){
            evidence.add(Evidence.CONFIG_RELOAD);
            evidence.add(Evidence.MUTATION);
        }
        // An arbitrary expected-output marker is an observation, not proof of gameplay.
        if (explicitlyVerified(result)) evidence.add(Evidence.VERIFIED);
    }

    private static boolean explicitlyVerified(JsonObject o) {
        if (flag(o, "expected_output_observed") || "EXPECTED_OUTPUT_OBSERVED".equals(text(o, "verification_status"))) return false;
        return flag(o, "semantic_verified") || flag(o, "verified_success") || flag(o, "verification_passed") || flag(o, "outcome_verified");
    }

    /** A hard stop persists through retries; an explicit admin replan can open a
     * new investigative epoch, never clearing unknown or failed mutation receipts. */
    public synchronized void acknowledgeReplan() {
        hardStopReason = null;
        resetReadEpoch();
        repeatedMutation = 0;
        consecutiveFailedMutations = 0;
        lastMutationPair = null;
        observedChangedRead = false;
    }

    private void resetReadEpoch() {
        history.clear();
        lastReadFingerprint.clear();
        epochReadReceipts.clear();
        epochLogFacts.clear();
        noProgressReads = 0;
        noProgressDebt = 0;
    }

    private static String logFact(String line) {
        return LOG_TIME_PREFIX.matcher(line.strip()).replaceFirst("").stripTrailing();
    }

    private static String semanticLogFingerprint(String tool, JsonObject result) {
        if (!tool.equals("get_server_logs") || !result.has("logs") || !result.get("logs").isJsonArray())
            return null;
        // Order/count variations in repeated log windows are not new messages.
        Set<String> facts = new java.util.TreeSet<>();
        for (JsonElement line : result.getAsJsonArray("logs")) {
            if (!line.isJsonPrimitive() || !line.getAsJsonPrimitive().isString()) return null;
            facts.add(digest(logFact(line.getAsString())));
        }
        return digest(String.join("\n", facts));
    }

    private static String logSignature(JsonObject args) {
        String query = text(args, "query").toLowerCase(Locale.ROOT);
        return "get_server_logs:" + digest(logFile(args) + "\n" + query);
    }

    private static String logFile(JsonObject args) {
        String file = text(args, "log_file");
        return file.isBlank() ? "latest.log" : file;
    }

    private Decision decision(boolean stop, boolean block, String reason, int repeats) {
        return new Decision(stop, block, reason, repeats, noProgressReads + consecutiveFailedMutations);
    }

    private int addHistory(String sig, String fingerprint, boolean read) {
        Entry current = new Entry(sig, fingerprint, read);
        history.addLast(current);
        while (history.size() > WINDOW) history.removeFirst();
        int n = 0;
        for (Entry e : history) if (e.equals(current)) n++;
        return n;
    }

    private boolean hasUnchangedCycle() {
        List<Entry> h = new ArrayList<>(history);
        int n = h.size();
        for (int period = 2; period <= 6; period++) {
            int cycles = period == 2 ? 3 : 2;
            int size = period * cycles;
            if (n < size) continue;
            List<Entry> tail = h.subList(n - size, n);
            if (tail.stream().anyMatch(x -> !x.read())) continue;
            if (tail.subList(0, period).stream().map(Entry::signature).distinct().count() < 2) continue;
            boolean same = true;
            for (int i = period; i < tail.size(); i++) if (!tail.get(i).equals(tail.get(i % period))) { same = false; break; }
            if (same) return true;
        }
        return false;
    }

    private static boolean isConfigReload(JsonObject args){
        String action=text(args,"action");
        return action.equalsIgnoreCase("reload")||action.equalsIgnoreCase("reload_config");
    }
    private static boolean isMutation(String tool, JsonObject args) {
        String n = kind(tool);
        if (n.equals("plugin_control")) return isConfigReload(args);
        if (READ_TOOLS.contains(n)) return false;
        return MUTATING_TOOLS.contains(n) || n.startsWith("send_") || n.startsWith("create_") || n.startsWith("delete_") || n.startsWith("edit_") || n.startsWith("update_") || n.startsWith("write_") || n.startsWith("publish_");
    }

    private static String kind(String tool) { return tool == null ? "" : tool.trim().toLowerCase(Locale.ROOT); }

    private static String scope(String name, JsonObject args) {
        for (String key : List.of("path", "file_path", "file", "plugin_name", "player", "name", "channel_id", "command")) {
            String v = text(args, key);
            if (!v.isBlank()) return key.equals("path") || key.equals("file_path") || key.equals("file") ? "file:" + v.replace('\\', '/') : key + ":" + v;
        }
        return "tool:" + name;
    }

    /** Only affirmative typed evidence of non-execution is eligible for supersession. */
    private static boolean definitelyNotExecuted(String tool, JsonObject result) {
        if (unknownOutcome(result)) return false;
        if ("NOT_EXECUTED".equals(text(result, "command_status"))) return true;
        String status = text(result, "outcome") + " " + text(result, "status") + " " + text(result, "state") + " " + text(result, "execution_status");
        if (KNOWN_NOT_RUN.matcher(status).find()) return true;
        // Exact codes emitted by SafeTextFile/EditFileTool before their atomic replace.
        return FILE_WRITES.contains(tool) && (hasFalse(result, "write_committed")
                || Set.of("VERSION_CONFLICT", "OLD_TEXT_NOT_FOUND", "AMBIGUOUS_MATCH", "INVALID_ARGUMENT",
                        "INVALID_ARGUMENTS", "FILE_NOT_FOUND", "INVALID_ENCODING", "NOT_REGULAR_FILE",
                        "FILE_TOO_LARGE", "MIXED_LINE_ENDINGS", "ATOMIC_WRITE_UNSUPPORTED", "INVALID_YAML")
                        .contains(text(result, "error_code")));
    }

    private static String effectKey(String tool, JsonObject args) {
        String path = fileScope(args);
        if (tool.equals("execute_command")) {
            String command = canonicalCommand(text(args, "command"));
            String skript = org.vaylorm.mattikagent.tools.NamedReload.skriptBasename(command);
            if (!skript.isBlank()) return "reload:skript:" + skript;
            if (org.vaylorm.mattikagent.tools.NamedReload.denizenScripts(command)) return "reload:denizen";
            if (command.matches("(?i)(?:executableitems:)?(?:ei|executableitems)\\s+reload")) return "reload:ei";
            return command.isBlank() ? "" : "command:" + command;
        }
        if (path.isBlank()) return "";
        // A whole-file write can supersede an earlier noncommitted whole-file write;
        // an edit/patch/delete/rollback is not interchangeable simply because paths match.
        if (tool.equals("write_config")) return "write:" + path;
        if (tool.equals("edit_file")) {
            String old = text(args, "old_text"), replacement = text(args, "new_text");
            return old.isBlank() ? "" : "edit:" + path + ":" + digest(old + "\0" + replacement + "\0" + text(args, "replace_all"));
        }
        if (tool.equals("patch_yaml_config")) {
            String key = text(args, "key");
            return key.isBlank() ? "" : "patch:" + path + ":" + digest(key + "\0" + normalize(args.get("value"), false));
        }
        if (tool.equals("delete_file")) return "delete:" + path;
        return "";
    }

    private static boolean verifiedEffect(String tool, JsonObject args, JsonObject result) {
        if (FILE_WRITES.contains(tool)) return flag(result, "write_committed")
                && !fileScope(args).isEmpty() && fileScope(args).equals(normalizePath(text(result, "path")))
                && text(result, "version").matches("sha256:[a-f0-9]{64}");
        if (tool.equals("delete_file")) return !fileScope(args).isEmpty()
                && fileScope(args).equals(normalizePath(text(result, "deleted_path")));
        return tool.equals("execute_command") && (reloadProof(tool, args, result) != null || explicitlyVerified(result));
    }

    private static boolean unknownOutcome(JsonObject result) {
        if (flag(result, "outcome_unknown") || flag(result, "reload_outcome_unknown") || flag(result, "unknown_outcome") || flag(result, "execution_unknown") || flag(result, "may_have_executed")) return true;
        String status = text(result, "outcome") + " " + text(result, "status") + " " + text(result, "state") + " " + text(result, "execution_status") + " " + text(result, "command_status") + " " + text(result, "reload_status");
        if (UNKNOWN_STATUS.matcher(status).find()) return true;
        if (KNOWN_NOT_RUN.matcher(status).find()) return false;
        return UNCERTAIN_ERROR.matcher(text(result, "error")).find();
    }

    private static String signature(String tool, JsonObject args) {
        // Key order must not defeat the guard; preserve case, values and array order.
        JsonObject input = args == null ? new JsonObject() : args;
        // Verification metadata cannot make repeating a possibly executed command safe.
        if (kind(tool).equals("execute_command")) {
            input = input.deepCopy();
            input.remove("expected_output_line");
        }
        return kind(tool) + ":" + digest(normalize(input, false).toString());
    }

    private static JsonElement normalize(JsonElement e, boolean result) {
        if (e == null || e.isJsonNull()) return JsonNull.INSTANCE;
        if (e.isJsonObject()) {
            Map<String, JsonElement> ordered = new TreeMap<>(e.getAsJsonObject().asMap());
            JsonObject o = new JsonObject();
            for (var entry : ordered.entrySet()) {
                if (result && VOLATILE_RESULT_KEYS.contains(entry.getKey().toLowerCase(Locale.ROOT))) continue;
                o.add(entry.getKey(), normalize(entry.getValue(), result));
            }
            return o;
        }
        if (e.isJsonArray()) {
            JsonArray a = new JsonArray();
            for (JsonElement element : e.getAsJsonArray()) a.add(normalize(element, result));
            return a;
        }
        if (result && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) return new JsonPrimitive(e.getAsString().replace("\r\n", "\n").stripTrailing());
        return e.deepCopy();
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 missing", impossible);
        }
    }

    private static String text(JsonObject o, String key) {
        if (o == null || !o.has(key) || !o.get(key).isJsonPrimitive()) return "";
        return o.get(key).getAsString().trim();
    }

    private static boolean flag(JsonObject o, String key) { return "true".equalsIgnoreCase(text(o, key)); }
    private static boolean hasFalse(JsonObject o, String key) { return "false".equalsIgnoreCase(text(o, key)); }

    private static <K, V> void trim(Map<K, V> m) {
        while (m.size() > MAX_TRACKED_SIGNATURES) m.remove(m.keySet().iterator().next());
    }

    // Distinguish deleting/creating/restoring an artifact from changing a field
    // inside it. In particular "removed a lore line from the file" is an edit,
    // not delete_file; do not jump across sentences to find a noun.
    private static Pattern fileObjectClaim(String verb) {
        String modifiers = "(?:(?:the|a|an|new|old|original|previous|existing|target|нов\\p{L}*|стар\\p{L}*|исходн\\p{L}*|прежн\\p{L}*|существующ\\p{L}*|эт\\p{L}*|нужн\\p{L}*|целев\\p{L}*|лишн\\p{L}*|только)\\s+){0,3}";
        String passiveModifiers = "(?:(?:был[аио]?|was|were|has been|have been|успешно|successfully)\\s+){0,3}";
        return Pattern.compile("(?iuU)(?:\\b" + verb + "\\b\\s+" + modifiers + CREATED_ARTIFACT
                + "|" + CREATED_ARTIFACT + "\\s+" + passiveModifiers + "\\b" + verb + "\\b)");
    }

    private static Pattern claim(String verb) { return claim(verb, ARTIFACT); }

    private static Pattern claim(String verb, String artifact) {
        return Pattern.compile("(?iuU)(?:\\b" + verb + "\\b[^.!?;\\n]{0,36}?" + artifact + "|" + artifact + "\\s+(?:(?:был[аоы]?|was|were|has been|have been|успешно|successfully)\\s+){0,3}\\b" + verb + "\\b)");
    }

    private static boolean asserted(Pattern pattern, String prose) {
        Matcher m = pattern.matcher(prose);
        while (m.find()) {
            if (assertedMatch(m, prose)) return true;
        }
        return false;
    }
    private static boolean assertedMatch(Matcher m, String prose) {
        String match = m.group();
        String prefix = prose.substring(Math.max(0, m.start() - 150), m.start());
        if (NEGATED_PREFIX.matcher(prefix).find() || HYPOTHETICAL_PREFIX.matcher(prefix).find()) return false;
        return !Pattern.compile("(?iuU)\\b(?:не|not|never|не был[аоы]?)\\s+", Pattern.UNICODE_CASE).matcher(match).find();
    }
}