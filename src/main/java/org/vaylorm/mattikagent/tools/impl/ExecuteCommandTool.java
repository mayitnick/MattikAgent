package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.NamedReload;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

public class ExecuteCommandTool implements AgentTool {

    private final Plugin plugin;
    private final RconClient rconClient;

    public ExecuteCommandTool(Plugin plugin) {
        this(plugin, null);
    }

    public ExecuteCommandTool(RconClient rconClient) {
        this(null, rconClient);
    }

    public ExecuteCommandTool(Plugin plugin, RconClient rconClient) {
        this.plugin = plugin;
        this.rconClient = rconClient;
    }

    @Override
    public String getName() {
        return "execute_command";
    }

    @Override
    public String getDescription() {
        return "Dispatch a server console command. For validated gameplay files use documented reload commands: ei reload (ExecutableItems), sk reload <script-name> (Skript), denizen reload scripts (Denizen). A typed reload report is not gameplay proof. Generic dispatch is not verified success. Known plugin roots are checked against installed/enabled plugins before local dispatch. Command sender output and nearby server logs are captured separately; nearby logs are diagnostic context, not necessarily caused by the command. Use observation_wait_ms for slower asynchronous output; never blindly repeat a command to obtain its output.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject cmdProp = new JsonObject();
        cmdProp.addProperty("type", "string");
        cmdProp.addProperty("description", "Команда для выполнения (без ведущего слэша '/')");
        properties.add("command", cmdProp);
        JsonObject expected = new JsonObject();
        expected.addProperty("type", "string");
        expected.addProperty("description", "Optional exact single output line expected from this command (max 160 chars). Only use a distinctive, known test marker. A matching sender output or freshly appended server-thread log line confirms that observation, not every effect of the command.");
        properties.add("expected_output_line", expected);
        JsonObject observation = new JsonObject();
        observation.addProperty("type", "integer");
        observation.addProperty("description", "Optional bounded post-dispatch observation window in milliseconds (0–5000). Default 1000 for generic commands, 3000 for documented reload/expected-output commands. Does not wait on the main server thread.");
        properties.add("observation_wait_ms", observation);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("command");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        if (args == null || !args.has("command") || args.get("command").isJsonNull()) {
            result.addProperty("success", false);
            result.addProperty("error", "Не указана команда.");
            result.addProperty("error_code", "INVALID_ARGUMENTS");
            result.addProperty("command_status", "NOT_EXECUTED");
            return result;
        }

        String command = args.get("command").getAsString().trim();
        if (command.startsWith("/")) {
            command = command.substring(1);
        }
        if (command.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Команда не может быть пустой.");
            result.addProperty("error_code", "INVALID_ARGUMENTS");
            result.addProperty("command_status", "NOT_EXECUTED");
            return result;
        }

        String expectedOutput = args.has("expected_output_line") && !args.get("expected_output_line").isJsonNull()
                ? args.get("expected_output_line").getAsString() : "";
        if (expectedOutput.length() > 160 || expectedOutput.contains("\n") || expectedOutput.contains("\r")
                || expectedOutput.indexOf(0) >= 0 || (!expectedOutput.isEmpty() && expectedOutput.isBlank())) {
            result.addProperty("success", false);
            result.addProperty("error_code", "INVALID_EXPECTED_OUTPUT");
            result.addProperty("command_status", "NOT_EXECUTED");
            result.addProperty("error", "Expected output must be a nonblank single line of at most 160 characters.");
            return result;
        }
        final String finalCommand = command;
        int observationWait = !reloadFamily(finalCommand).isEmpty() || !expectedOutput.isBlank() ? 3000 : 1000;
        if(args.has("observation_wait_ms") && !args.get("observation_wait_ms").isJsonNull())
            observationWait=Math.max(0,Math.min(5000,args.get("observation_wait_ms").getAsInt()));

        // 1. Если запущен внутри Paper/Bukkit сервера
        boolean bukkitAvailable = false;
        try {
            bukkitAvailable = Bukkit.getServer() != null && plugin != null && plugin.isEnabled();
        } catch (Throwable ignored) {}

        if (bukkitAvailable) {
            try {
                return asResult(finalCommand, dispatchBukkitCommand(plugin, null, finalCommand, expectedOutput, observationWait), expectedOutput);
            } catch (DispatchFailure failure) {
                return failedResult(finalCommand, failure);
            }
        }

        // 2. Если Bukkit недоступен, но настроен RCON (Standalone CLI режим)
        if (rconClient != null) {
            try {
                String rconOutput = rconClient.sendCommand(finalCommand);
                JsonObject rconResult = asResult(finalCommand,
                        new DispatchOutcome(true, boundedOutput(rconOutput), "", "", "RCON_RESPONSE_ONLY"), expectedOutput);
                rconResult.addProperty("source", "rcon");
                return rconResult;
            } catch (Exception e) {
                // The socket might have failed after the command reached the server.
                return failedResult(finalCommand, new DispatchFailure(DispatchStatus.UNKNOWN,
                        "RCON command outcome is unknown: " + e.getClass().getSimpleName(), e));
            }
        }

        // 3. Сервер оффлайн
        return failedResult(finalCommand, new DispatchFailure(DispatchStatus.NOT_EXECUTED,
                "No active Minecraft server/command dispatcher; command not sent.", null));
    }

    public enum DispatchStatus { DISPATCHED_UNVERIFIED, REJECTED, NOT_EXECUTED, UNKNOWN }

    /** The returned output is only the command sender's output (or RCON response). */
    public record DispatchOutcome(boolean dispatched, String output, String unattributedLogTail,
                                  String nearbyLogContext, String logCaptureStatus) {
        public DispatchOutcome(boolean dispatched, String output, String unattributedLogTail) {
            this(dispatched,output,unattributedLogTail,"","");
        }
        public DispatchOutcome(boolean dispatched, String output) { this(dispatched, output, ""); }
        public DispatchStatus status() { return dispatched ? DispatchStatus.DISPATCHED_UNVERIFIED : DispatchStatus.REJECTED; }
        public String requireDispatchedOutput() throws DispatchFailure {
            if (!dispatched) throw new DispatchFailure(DispatchStatus.REJECTED,
                    "Server rejected command dispatch; actual desired state was not verified.", null);
            return output;
        }
    }

    public static final class DispatchFailure extends Exception {
        private final DispatchStatus status;
        private final org.vaylorm.mattikagent.tools.PluginGrounding.Block grounding;
        DispatchFailure(DispatchStatus status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
            this.grounding = null;
        }
        DispatchFailure(org.vaylorm.mattikagent.tools.PluginGrounding.Block block){
            super(block.guidance());this.status=DispatchStatus.NOT_EXECUTED;this.grounding=block;
        }
        public String errorCode(){return grounding==null?null:grounding.code();}
        public DispatchStatus status() { return status; }
    }

    static JsonObject asResult(String command, DispatchOutcome outcome) {
        return asResult(command, outcome, "");
    }

    private static final Pattern SERVER_LINE = Pattern.compile("^\\[\\d{2}:\\d{2}:\\d{2}\\] \\[Server thread/INFO\\]: (.*)$");

    private static final String OBSERVATION_INCOMPLETE = "[command observation incomplete]";
    private static final String SENDER_TRUNCATED = "[command sender output truncated";
    private static final Pattern EI_RELOAD = Pattern.compile("(?i)^(?:executableitems:)?(?:ei|executableitems)\\s+reload$");
    private static final Pattern EI_ASYNC_LINE = Pattern.compile("^\\[\\d{2}:\\d{2}:\\d{2}\\] \\[Folia Async Scheduler Thread #\\d+/INFO\\]: (.*)$");
    private static final Pattern LOG_LINE = Pattern.compile("^\\[\\d{2}:\\d{2}:\\d{2}\\] \\[[^\\]]+/(INFO|WARN|ERROR|SEVERE)\\]: (.*)$");
    private static final Pattern SOURCE_TAG = Pattern.compile("^\\[([^\\]]{1,100})\\]\\s*");

    static String redactOutput(String value) {
        if(value==null) return "";
        // Preserve normal diagnostic text, mask common credential representations.
        return ReadConfigTool.maskSensitiveLine(value)
                .replaceAll("(?i)(authorization\\s*[:=]\\s*(?:bearer|basic)\\s+)[^\\s,;]+", "$1[REDACTED]")
                .replaceAll("(?i)([\\\"'](?:api[_-]?key|token|password|secret)[\\\"']\\s*:\\s*[\\\"'])[^\\\"'\\r\\n]+", "$1[REDACTED]");
    }

    private static String boundedOutput(String value) {
        String redacted=redactOutput(value);
        int limit=16*1024;
        if(redacted.length()<=limit)return redacted;
        return redacted.substring(0,limit/2)+"\n[command sender output truncated: omitted "+
                (redacted.length()-limit)+" chars]\n"+redacted.substring(redacted.length()-limit/2);
    }

    private static String reloadFamily(String command) {
        if (!NamedReload.skriptBasename(command).isEmpty()) return "skript";
        if (EI_RELOAD.matcher(command).matches()) return "executableitems";
        if (NamedReload.denizenScripts(command)) return "denizen";
        return "";
    }

    private static String plain(String line) {
        return line.replaceAll("(?i)§[0-9a-fk-orx]", "").strip();
    }

    private static boolean errorText(String line) {
        String lower=plain(line).toLowerCase(java.util.Locale.ROOT);
        Matcher tagged=SOURCE_TAG.matcher(lower); if(tagged.find())lower=lower.substring(tagged.end());
        // Explicit negative outcomes, rather than a benign mention of a warning counter.
        return lower.startsWith("error:") || lower.contains("error loading your scripts")
                || lower.contains("failed to") || lower.contains("exception")
                || lower.matches(".*(?:[1-9]\\d*) errors?(?:[.!)]|\\s|$).*");
    }

    private static boolean relevantWarning(String line, String family) {
        Matcher log=LOG_LINE.matcher(line);
        if (!log.matches() || log.group(1).equals("INFO")) return false;
        String payload=log.group(2);
        Matcher tag=SOURCE_TAG.matcher(payload);
        if (!tag.find()) return true; // unknown origin cannot be safely discounted
        String source=tag.group(1).toLowerCase(java.util.Locale.ROOT);
        String lowerPayload=payload.toLowerCase(java.util.Locale.ROOT);
        if (lowerPayload.contains(family)) return true;
        return source.equals(family) || family.equals("executableitems") && source.equals("score")
                || family.equals("denizen") && source.equals("denizencore")
                || family.equals("skript") && source.startsWith("skript");
    }

    private static boolean incomplete(DispatchOutcome outcome) {
        return outcome.output().contains(SENDER_TRUNCATED)
                || outcome.unattributedLogTail().contains(OBSERVATION_INCOMPLETE)
                || "OBSERVATION_INCOMPLETE".equals(outcome.logCaptureStatus());
    }

    private static boolean commandSenderFailed(DispatchOutcome outcome) {
        for (String line : outcome.output().split("\\R")) if (errorText(line)) return true;
        return false;
    }

    private static String skriptReloadReceipt(String command, DispatchOutcome outcome) {
        String script=NamedReload.skriptBasename(command);
        if (!outcome.dispatched() || script.isEmpty() || incomplete(outcome) || commandSenderFailed(outcome)) return "";
        Pattern success=Pattern.compile("^(?:\\[Skript\\] )?Successfully reloaded "+Pattern.quote(script)+"\\. \\(\\d+ms\\)$");
        String sender="", receipt="", start="";
        for (String line:outcome.output().split("\\R")) if(success.matcher(plain(line)).matches()) sender=plain(line);
        for (String line:outcome.unattributedLogTail().split("\\R")) {
            Matcher log=SERVER_LINE.matcher(line);
            if(log.matches() && log.group(1).equals("[Skript] Reloading "+script+"...")) {
                if(!start.isEmpty() && (!start.equals(line) || !receipt.isEmpty())) return "";
                start=line; continue;
            }
            if (!start.isEmpty() || !sender.isEmpty()) {
                if(relevantWarning(line,"skript") || log.matches() && errorText(log.group(1))) return "";
                if(log.matches() && success.matcher(log.group(1)).matches() && !start.isEmpty()) receipt=line;
                if(log.matches() && log.group(1).startsWith("[Skript] Reloading ") && !start.isEmpty()) return "";
            }
        }
        return !sender.isEmpty()?sender:receipt;
    }

    /** A fresh named failure is evidence of a reported failure, never a successful dispatch receipt. */
    private static String skriptFailureReport(String command, DispatchOutcome out) {
        String script=NamedReload.skriptBasename(command);
        if(!out.dispatched()||script.isEmpty())return "";
        Pattern failed=Pattern.compile("^(?:\\[Skript\\] )?Encountered [1-9]\\d* errors? while reloading "+Pattern.quote(script)+"! \\(\\d+ms\\)$");
        for(String line:out.output().split("\\R"))if(failed.matcher(plain(line)).matches())return plain(line);
        if(incomplete(out))return "";
        boolean started=false;
        for(String line:out.unattributedLogTail().split("\\R")){
            Matcher log=SERVER_LINE.matcher(line);
            if(!log.matches())continue;
            String payload=log.group(1);
            if(payload.startsWith("[Skript] Reloading ")){
                if(started)return ""; // ambiguous concurrent/nested reload
                started=payload.equals("[Skript] Reloading "+script+"...");
            }
            if(started&&failed.matcher(plain(payload)).matches())return line;
        }
        return "";
    }

    /** Keep the exact failure block independent of the broad nearby log tail. */
    private static String skriptDiagnostic(String command, DispatchOutcome out) {
        String script=NamedReload.skriptBasename(command);
        if(script.isEmpty()||skriptFailureReport(command,out).isEmpty())return "";
        StringBuilder block=new StringBuilder();
        boolean current=false;
        for(String line:out.unattributedLogTail().split("\\R")){
            Matcher log=SERVER_LINE.matcher(line);
            if(!log.matches())continue;
            String payload=log.group(1);
            if(payload.equals("[Skript] Reloading "+script+"...")){current=true;continue;}
            if(current && (payload.matches("Line \\d+: \\("+Pattern.quote(script)+"\\)") ||
                    payload.startsWith("    ") || payload.contains("while reloading "+script+"!"))){
                if(block.length()+line.length()+1>3000)break;
                if(block.length()>0)block.append('\n');
                block.append(line);
            }
        }
        return block.toString();
    }

    /** Exact fresh start, loaded count and completion on one thread. Never gameplay proof. */
    private static String eiReloadReceipt(String command, DispatchOutcome outcome) {
        if (!outcome.dispatched() || !EI_RELOAD.matcher(command).matches() || incomplete(outcome) || commandSenderFailed(outcome)) return "";
        boolean count=false;
        String startLine="", countThread="",receipt="";
        for (String line:outcome.unattributedLogTail().split("\\R")) {
            Matcher sync=SERVER_LINE.matcher(line),async=EI_ASYNC_LINE.matcher(line);
            if(sync.matches() && sync.group(1).equals("ExecutableItems Reloading...")) {
                if(!startLine.isEmpty() && (!line.equals(startLine)||count||!receipt.isEmpty())) return "";
                startLine=line; continue;
            }
            if(startLine.isEmpty()) continue;
            if(relevantWarning(line,"executableitems")) return "";
            String payload=sync.matches()?sync.group(1):async.matches()?async.group(1):"";
            if(!payload.isBlank() && payload.toLowerCase(java.util.Locale.ROOT).contains("executableitems") && errorText(payload))return "";
            int marker=line.indexOf("]: ");
            String thread=marker<0?"":line.substring(line.indexOf("] [")+2,marker);
            if(payload.matches("ExecutableItems Amount of Executable Items configurations loaded: \\d+")) {
                if(count && !countThread.equals(thread)) return "";
                count=true;countThread=thread;
            }
            if(count&&!countThread.isBlank()&&thread.equals(countThread)&&payload.equals("ExecutableItems Successfully reloaded !")) receipt=line;
        }
        return receipt;
    }

    /** Denizen logs completion even on failure. Only sender completion plus absence
     * of contradictory evidence supports a typed report, not arbitrary nearby log success. */
    private static String denizenReloadReceipt(String command, DispatchOutcome outcome) {
        if(!outcome.dispatched()||!NamedReload.denizenScripts(command)||incomplete(outcome)||commandSenderFailed(outcome)) return "";
        String receipt="";
        for(String line:outcome.output().split("\\R"))
            if(plain(line).equals("Denizen/scripts/... reloaded from disk to memory.")) receipt=plain(line);
        for(String line:outcome.unattributedLogTail().split("\\R")) {
            if(relevantWarning(line,"denizen") || line.toLowerCase(java.util.Locale.ROOT).contains("error loading your scripts")) return "";
        }
        return receipt;
    }

    private static String expectedOutputSource(DispatchOutcome outcome, String expected) {
        if (!outcome.dispatched() || expected == null || expected.isBlank() || expected.length() > 160 || expected.contains("\n") || expected.contains("\r")) return "";
        for (String line : outcome.output().split("\\R")) if (line.equals(expected)) return "command_sender";
        if (outcome.unattributedLogTail().contains(OBSERVATION_INCOMPLETE)) return "";
        for (String line : outcome.unattributedLogTail().split("\\R")) {
            Matcher log = SERVER_LINE.matcher(line);
            if (log.matches() && log.group(1).equals(expected)) return "fresh_server_thread_log";
        }
        return "";
    }

    static JsonObject asResult(String command, DispatchOutcome outcome, String expectedOutput) {
        JsonObject result = new JsonObject();
        result.addProperty("success", outcome.dispatched());
        result.addProperty("command", command);
        result.addProperty("command_status", outcome.status().name());
        result.addProperty("verification_status", "UNVERIFIED");
        result.addProperty("verified", false);
        result.addProperty("retryable", false);
        result.addProperty("output", outcome.output());
        result.addProperty("output_captured", !outcome.output().isEmpty());
        if(!outcome.logCaptureStatus().isEmpty()) result.addProperty("log_capture_status", outcome.logCaptureStatus());
        if(!outcome.nearbyLogContext().isEmpty() && !outcome.nearbyLogContext().equals(outcome.unattributedLogTail())) {
            result.addProperty("nearby_server_log_context",outcome.nearbyLogContext());
            result.addProperty("nearby_log_note","Bounded, redacted observations after dispatch. May include unrelated activity. Not proof of arbitrary side effects.");
        }
        if (!outcome.unattributedLogTail().isEmpty()) {
            result.addProperty("unattributed_server_log_tail", outcome.unattributedLogTail());
            result.addProperty("log_tail_note", "Nearby server log lines are not attributed to this command and are not proof of success.");
        }
        if (!outcome.dispatched()) {
            result.addProperty("error_code", "COMMAND_REJECTED");
            result.addProperty("error", "Server rejected command dispatch (possibly unknown command or invalid arguments).");
            result.addProperty("message", "No successful dispatch confirmed.");
        } else {
            String failureReceipt=skriptFailureReport(command,outcome);
            String diagnostic=skriptDiagnostic(command,outcome);
            String receipt = failureReceipt.isEmpty()?skriptReloadReceipt(command, outcome):"";
            String observedSource = expectedOutputSource(outcome, expectedOutput);
            String eiReceipt = eiReloadReceipt(command, outcome);
            String denizenReceipt = denizenReloadReceipt(command, outcome);
            if (!receipt.isEmpty()) {
                result.addProperty("reload_verified", true);
                result.addProperty("reload_receipt", receipt);
                result.addProperty("verification_status", "NAMED_SKRIPT_RELOAD_REPORTED");
                result.addProperty("message", "Skript reported a successful reload of the exact named script. Gameplay or other side effects remain unverified.");
            } else if (!eiReceipt.isEmpty()) {
                result.addProperty("reload_verified", true);
                result.addProperty("reload_receipt", eiReceipt);
                result.addProperty("verification_status", "EXECUTABLEITEMS_RELOAD_REPORTED");
                result.addProperty("message", "Fresh server logs report ExecutableItems reloaded and configurations loaded. Individual item gameplay remains unverified.");
            } else if (!denizenReceipt.isEmpty()) {
                result.addProperty("reload_verified", true);
                result.addProperty("reload_receipt", denizenReceipt);
                result.addProperty("verification_status", "DENIZEN_SCRIPTS_RELOAD_REPORTED");
                result.addProperty("message", "Denizen reported scripts reloaded without a reported script-loading error. Gameplay remains unverified.");
            } else {
                result.addProperty("message", "Command dispatched; verify the intended server state separately.");
                if (!reloadFamily(command).isEmpty()) {
                    String observation=!failureReceipt.isEmpty()?"TARGET_REPORTED_ERROR":commandSenderFailed(outcome)?"SENDER_REPORTED_ERROR":incomplete(outcome)?"OBSERVATION_INCOMPLETE":"NO_UNAMBIGUOUS_RELOAD_RECEIPT";
                    result.addProperty("reload_observation_status",observation);
                    if(!failureReceipt.isEmpty()){
                        result.addProperty("reload_error",failureReceipt);
                        if(!diagnostic.isEmpty())result.addProperty("command_diagnostic",diagnostic);
                    }
                }
            }
            if (expectedOutput != null && !expectedOutput.isBlank()) {
                result.addProperty("expected_output_observed", !observedSource.isEmpty());
                if (!observedSource.isEmpty()) {
                    result.addProperty("observed_output_line", expectedOutput);
                    result.addProperty("output_evidence_source", observedSource);
                    if (!result.has("reload_verified")) result.addProperty("verification_status", "EXPECTED_OUTPUT_OBSERVED");
                    result.addProperty("verification_scope", "Exact output observed; a fresh log match is not conclusive attribution or proof of arbitrary side effects.");
                }
            }
        }
        return result;
    }

    static JsonObject failedResult(String command, DispatchFailure failure) {
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.addProperty("command", command);
        result.addProperty("command_status", failure.status().name());
        result.addProperty("verification_status", "UNVERIFIED");
        result.addProperty("verified", false);
        result.addProperty("retryable", false);
        result.addProperty("outcome_unknown", failure.status() == DispatchStatus.UNKNOWN);
        result.addProperty("error_code", failure.status() == DispatchStatus.UNKNOWN ? "COMMAND_OUTCOME_UNKNOWN"
                : failure.status() == DispatchStatus.REJECTED ? "COMMAND_REJECTED" : "COMMAND_NOT_EXECUTED");
        if(failure.grounding!=null){
            result.addProperty("error_code",failure.grounding.code());
            result.addProperty("required_plugin",failure.grounding.plugin());
            result.addProperty("recommended_tool",failure.grounding.plugin().equals("LuckPerms")?"inspect_ei_access":"plugin_control");
        }
        result.addProperty("error", failure.getMessage());
        return result;
    }

    /** A cancellation guard checked by the scheduled callback, not just its waiter. */
    static final class QueuedDispatch<T> implements Runnable {
        enum Phase { QUEUED, RUNNING, CANCELLED, FINISHED }
        private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.QUEUED);
        private final Callable<T> operation;
        private final CompletableFuture<T> result = new CompletableFuture<>();
        QueuedDispatch(Callable<T> operation) { this.operation = operation; }
        @Override public void run() {
            if (!phase.compareAndSet(Phase.QUEUED, Phase.RUNNING)) return;
            try { result.complete(operation.call()); }
            catch (Throwable t) { result.completeExceptionally(t); }
            finally { phase.set(Phase.FINISHED); }
        }
        boolean cancelBeforeStart() {
            if (!phase.compareAndSet(Phase.QUEUED, Phase.CANCELLED)) return false;
            result.cancel(false);
            return true;
        }
        T await(long time, TimeUnit unit) throws DispatchFailure {
            try { return result.get(time, unit); }
            catch (TimeoutException e) { throw waitFailure("Timed out waiting for the server command", e); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw waitFailure("Interrupted while waiting for the server command", e);
            }
            catch (ExecutionException e) {
                // A command implementation can throw after performing mutations.
                Throwable cause = e.getCause();
                // Only our preflight block carries a typed, proven not-dispatched receipt.
                if(cause instanceof DispatchFailure blocked&&blocked.grounding!=null)throw blocked;
                String type = cause == null ? "unknown" : cause.getClass().getSimpleName();
                throw new DispatchFailure(DispatchStatus.UNKNOWN,
                        "Command dispatch raised " + type + "; it may have partially executed. Verify server state before taking further action.", e);
            }
        }
        private DispatchFailure waitFailure(String reason, Exception e) {
            boolean cancelled = cancelBeforeStart();
            return new DispatchFailure(cancelled ? DispatchStatus.NOT_EXECUTED : DispatchStatus.UNKNOWN,
                    reason + (cancelled ? "; queued callback was cancelled before it started."
                            : "; callback already started. Do not retry blindly; verify server state."), e);
        }
    }

    // Paper can unwrap custom console senders to the actual console during dispatch;
    // authorization must carry provenance on the actual dispatch thread, not sender identity alone.
    private static final ThreadLocal<Integer> AGENT_DISPATCH_DEPTH = new ThreadLocal<>();
    public static boolean isAgentDispatchInProgress() { return AGENT_DISPATCH_DEPTH.get() != null; }
    static <T> T withAgentDispatch(Callable<T> call) throws Exception {
        Integer old = AGENT_DISPATCH_DEPTH.get();
        AGENT_DISPATCH_DEPTH.set(old == null ? 1 : old + 1);
        try { return call.call(); }
        finally { if (old == null) AGENT_DISPATCH_DEPTH.remove(); else AGENT_DISPATCH_DEPTH.set(old); }
    }

    static <T> T dispatchWithPluginPreflight(String command,
            java.util.function.Function<String,org.vaylorm.mattikagent.tools.PluginGrounding.State> lookup,
            Callable<T> operation) throws Exception {
        var block=org.vaylorm.mattikagent.tools.PluginGrounding.check(command,lookup);
        if(block!=null)throw new DispatchFailure(block);
        return operation.call();
    }

    public static DispatchOutcome dispatchBukkitCommand(Plugin plugin, File serverRoot, String command) throws Exception {
        return dispatchBukkitCommand(plugin, serverRoot, command, "", command!=null&&!reloadFamily(command.trim()).isEmpty()?3000:1000);
    }

    private static DispatchOutcome dispatchBukkitCommand(Plugin plugin, File serverRoot, String command, String expected,int waitMillis) throws Exception {
        String cleanCmd = command != null ? command.trim() : "";
        if (cleanCmd.startsWith("/")) cleanCmd = cleanCmd.substring(1).trim();
        final String finalCommand = cleanCmd;
        if (finalCommand.isBlank()) throw new DispatchFailure(DispatchStatus.NOT_EXECUTED, "Empty command.", null);
        if(org.vaylorm.mattikagent.diagnostics.InteractivePanelCommandGate.isPanelCommand(finalCommand))
            throw new DispatchFailure(DispatchStatus.NOT_EXECUTED,"Developer panel is restricted to interactive operators.",null);

        File latestLog = resolveLatestLogFile(plugin, serverRoot);
        var logEpoch = new AtomicReference<LogEpoch>();
        CapturingConsoleSender capturingSender = new CapturingConsoleSender();
        QueuedDispatch<Boolean> dispatch = new QueuedDispatch<>(() -> withAgentDispatch(() -> dispatchWithPluginPreflight(finalCommand,
                org.vaylorm.mattikagent.tools.PluginGrounding::bukkitState, () -> {
                    logEpoch.set(LogEpoch.capture(latestLog, finalCommand, expected));
                    return Bukkit.dispatchCommand(capturingSender, finalCommand);
                })));
        BukkitTask scheduled = null;
        try {
            if (Bukkit.isPrimaryThread()) dispatch.run();
            else scheduled = Bukkit.getScheduler().runTask(plugin, dispatch);
        } catch (RuntimeException failure) {
            boolean cancelled = dispatch.cancelBeforeStart();
            throw new DispatchFailure(cancelled ? DispatchStatus.NOT_EXECUTED : DispatchStatus.UNKNOWN,
                    "Could not schedule server command: " + failure.getClass().getSimpleName(), failure);
        }

        boolean dispatched;
        try { dispatched = dispatch.await(30, TimeUnit.SECONDS); }
        catch (DispatchFailure failure) {
            if (scheduled != null && failure.status() == DispatchStatus.NOT_EXECUTED) {
                // The guard already prevents late execution even if Bukkit cancellation fails.
                try { scheduled.cancel(); } catch (RuntimeException ignored) {}
            }
            throw failure;
        }
        String output=capturingSender.getOutputJoined();
        String scoped="", nearby="", status="UNAVAILABLE";
        LogEpoch epoch=logEpoch.get();
        if(epoch!=null){
            if(Bukkit.isPrimaryThread()){
                scoped=epoch.read(); status="PRIMARY_THREAD_SNAPSHOT";
            } else if(dispatched && (!reloadFamily(finalCommand).isEmpty() || !expected.isBlank())) {
                scoped=awaitCommandObservation(finalCommand,expected,capturingSender::getOutputJoined,epoch::read,waitMillis);
                status="BOUNDED_WINDOW";
            } else {
                awaitGenericObservation(capturingSender::getOutputJoined,()->{epoch.read();return epoch.nearbyContext();},waitMillis);
                scoped=epoch.read();status="BOUNDED_WINDOW";
            }
            nearby=epoch.nearbyContext();
            if(epoch.isIncomplete())status="OBSERVATION_INCOMPLETE";
            else if(epoch.nearbyTruncated())status="CONTEXT_TRUNCATED";
        } else if (!Bukkit.isPrimaryThread() && dispatched) {
            awaitGenericObservation(capturingSender::getOutputJoined,()->"",waitMillis);
        }
        output=capturingSender.getOutputJoined();
        return new DispatchOutcome(dispatched,output,scoped,nearby,status);
    }

    /** Generic commands may send additional lines after a synchronous acknowledgement.
     * Observe the full bounded window off the main thread; never retry the command. */
    static String awaitGenericObservation(java.util.function.Supplier<String> sender,
                                          java.util.function.Supplier<String> fresh,long waitMillis) {
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.max(0,waitMillis));
        String nearby="";
        do {
            if(Thread.currentThread().isInterrupted())break;
            nearby=fresh.get();
            if(nearby.contains(OBSERVATION_INCOMPLETE))break;
            long left=deadline-System.nanoTime();if(left<=0)break;
            try{Thread.sleep(Math.min(50,Math.max(1,TimeUnit.NANOSECONDS.toMillis(left))));}
            catch(InterruptedException stopped){Thread.currentThread().interrupt();break;}
        }while(true);
        return nearby;
    }

    static String awaitEiReloadTail(String command,String output,
                                    java.util.function.Supplier<String> freshTail,long waitMillis) {
        return awaitCommandObservation(command,"",()->output,freshTail,waitMillis);
    }

    static String awaitCommandObservation(String command,String expected,java.util.function.Supplier<String> sender,
                                          java.util.function.Supplier<String> freshTail,long waitMillis) {
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.max(0,waitMillis));
        long firstPositive=0;
        String nearby="";
        do {
            if(Thread.currentThread().isInterrupted())break;
            nearby=freshTail.get();
            DispatchOutcome out=new DispatchOutcome(true,sender.get(),nearby);
            boolean positive=!skriptReloadReceipt(command,out).isEmpty()||!eiReloadReceipt(command,out).isEmpty()
                    ||!denizenReloadReceipt(command,out).isEmpty()||!expectedOutputSource(out,expected).isEmpty()
                    ||!skriptFailureReport(command,out).isEmpty()||commandSenderFailed(out);
            long now=System.nanoTime();
            if(positive){if(firstPositive==0)firstPositive=now;else if(now-firstPositive>=TimeUnit.MILLISECONDS.toNanos(200))break;}
            else firstPositive=0;
            if(incomplete(out))break;
            long left=deadline-now;if(left<=0)break;
            try{Thread.sleep(Math.min(100,Math.max(1,TimeUnit.NANOSECONDS.toMillis(left))));}
            catch(InterruptedException stopped){Thread.currentThread().interrupt();break;}
        }while(true);
        return nearby;
    }

    /** Incremental bounded cursor from dispatch. Never trust a replacement/truncated
     * file or a partial line; keep only scoped evidence for a documented reload.
     * A scan limit or ambiguous epoch invalidates log receipts, not dispatch itself. */
    static final class LogEpoch {
        private static final int MAX_SCAN=256*1024, MAX_LINE=8192, MAX_EVIDENCE=16*1024;
        private final File file;
        private final Object fileKey;
        private final java.nio.file.attribute.FileTime creationTime;
        private final String family, expected, script;
        private boolean scriptDiagnosticActive, nearbyTailStarted;
        private final StringBuilder nearbyHead=new StringBuilder();
        private final java.util.Deque<String> nearbyTail=new java.util.ArrayDeque<>();
        private int nearbyTailChars, nearbyOmitted;
        private long cursor;
        private byte[] cursorAnchor;
        private int scanned;
        private boolean invalid, droppingLine, discardInitialContinuation;
        private final java.io.ByteArrayOutputStream partial=new java.io.ByteArrayOutputStream();
        private final StringBuilder evidence=new StringBuilder();
        private LogEpoch(File file,long offset,Object fileKey,java.nio.file.attribute.FileTime creationTime,String family,String expected,String script,boolean discardInitialContinuation,byte[] cursorAnchor) {
            this.file=file;this.cursor=offset;this.fileKey=fileKey;this.creationTime=creationTime;this.family=family;this.expected=expected;this.script=script;this.discardInitialContinuation=discardInitialContinuation;this.cursorAnchor=cursorAnchor;
        }
        static LogEpoch capture(File file,String command,String expected) {
            if(file==null)return null;
            try{
                var attrs=java.nio.file.Files.readAttributes(file.toPath(),java.nio.file.attribute.BasicFileAttributes.class);
                if(!attrs.isRegularFile())return null;
                byte[] anchor;
                try(RandomAccessFile raf=new RandomAccessFile(file,"r")){
                    anchor=anchorAt(raf,attrs.size());
                }
                boolean partialStart=anchor.length>0&&anchor[anchor.length-1]!='\n';
                return new LogEpoch(file,attrs.size(),attrs.fileKey(),attrs.creationTime(),reloadFamily(command),expected,NamedReload.skriptBasename(command),partialStart,anchor);
            }catch(java.io.IOException|RuntimeException unavailable){return null;}
        }
        // Windows file keys may be unavailable and timestamps can be reused by
        // replacement files; compare bytes immediately before the committed cursor too.
        private static byte[] anchorAt(RandomAccessFile raf,long end)throws java.io.IOException {
            int length=(int)Math.min(128,end);
            byte[] anchor=new byte[length];
            raf.seek(end-length);raf.readFully(anchor);return anchor;
        }
        private void keepNearby(String redacted) {
            int length=redacted.length()+1;
            if(!nearbyTailStarted&&nearbyHead.length()+length<=4096){
                nearbyHead.append(redacted).append('\n');return;
            }
            // Keep the earliest observations and most recent complete lines; omit middle noise.
            nearbyTailStarted=true;nearbyTail.addLast(redacted);nearbyTailChars+=length;
            while(nearbyTailChars>8192&&!nearbyTail.isEmpty()){
                nearbyTailChars-=nearbyTail.removeFirst().length()+1;nearbyOmitted++;
            }
        }
        String nearbyContext(){
            StringBuilder sb=new StringBuilder(nearbyHead);
            if(nearbyOmitted>0)sb.append("[nearby log context truncated: omitted ").append(nearbyOmitted).append(" lines]\n");
            for(String line:nearbyTail)sb.append(line).append('\n');
            if(invalid)sb.append(OBSERVATION_INCOMPLETE);
            return sb.toString().stripTrailing();
        }
        boolean nearbyTruncated(){return nearbyOmitted>0;}
        boolean isIncomplete(){return invalid || partial.size()>0 || discardInitialContinuation;}

        private void keep(String line) {
            String safe=redactOutput(line);
            keepNearby(safe);
            if(family.isEmpty()&&expected.isBlank())return;
            Matcher log=LOG_LINE.matcher(line);
            if(!family.isEmpty()){
                if(!log.matches())return;
                String payload=log.group(2), lower=payload.toLowerCase(java.util.Locale.ROOT);
                boolean target=lower.contains(family)||family.equals("skript")&&payload.startsWith("Successfully reloaded ")
                        ||family.equals("denizen")&&lower.contains("error loading your scripts");
                Matcher sync=SERVER_LINE.matcher(line);
                if(family.equals("skript")&&!script.isEmpty()&&sync.matches()){
                    if(payload.startsWith("[Skript] Reloading ")){
                        scriptDiagnosticActive=payload.equals("[Skript] Reloading "+script+"...");
                    }
                    if(scriptDiagnosticActive && (payload.matches("Line \\d+: \\("+Pattern.quote(script)+"\\)") ||
                            payload.startsWith("    ") || payload.contains("while reloading "+script+"!"))) target=true;
                    if(payload.startsWith("Successfully reloaded "+script+".") ||
                            payload.contains("while reloading "+script+"!"))scriptDiagnosticActive=false;
                }
                if(!target&&!relevantWarning(line,family)&&!payload.equals(expected))return;
            } else if(!expected.isBlank() && (!log.matches()||!log.group(2).equals(expected))) return;
            if(evidence.length()+safe.length()+1>MAX_EVIDENCE) {
                invalid=true;return;
            }
            if(evidence.length()>0)evidence.append('\n');
            evidence.append(safe);
        }
        private String incompleteTail() {
            return evidence.length()==0?OBSERVATION_INCOMPLETE:evidence+"\n"+OBSERVATION_INCOMPLETE;
        }
        String read() {
            if(invalid)return incompleteTail();
            try{
                var attrs=java.nio.file.Files.readAttributes(file.toPath(),java.nio.file.attribute.BasicFileAttributes.class);
                if(!attrs.isRegularFile()||attrs.size()<cursor||(!java.util.Objects.equals(fileKey,attrs.fileKey())||!creationTime.equals(attrs.creationTime()))){invalid=true;return incompleteTail();}
                long pending=attrs.size()-cursor;
                if(pending>MAX_SCAN-scanned){invalid=true;return incompleteTail();}
                try(RandomAccessFile raf=new RandomAccessFile(file,"r")){
                    if(!java.util.Arrays.equals(cursorAnchor,anchorAt(raf,cursor))){invalid=true;return incompleteTail();}
                    raf.seek(cursor);
                    byte[] buf=new byte[8192];
                    while(pending>0&&!invalid){
                        int n=raf.read(buf,0,(int)Math.min(pending,buf.length));
                        if(n<=0){invalid=true;break;}
                        cursor+=n;scanned+=n;pending-=n;
                        for(int i=0;i<n&&!invalid;i++){
                            int ch=buf[i]&255;
                            if(discardInitialContinuation){if(ch=='\n')discardInitialContinuation=false;continue;}
                            if(ch=='\n'){
                                if(droppingLine){invalid=true;break;}
                                keep(partial.toString(StandardCharsets.UTF_8).stripTrailing());partial.reset();
                            }else if(!droppingLine){
                                if(partial.size()>=MAX_LINE)droppingLine=true;
                                else partial.write(ch);
                            }
                        }
                    }
                    if(!invalid)cursorAnchor=anchorAt(raf,cursor);
                }
                var after=java.nio.file.Files.readAttributes(file.toPath(),java.nio.file.attribute.BasicFileAttributes.class);
                if(after.size()<cursor||(!java.util.Objects.equals(fileKey,after.fileKey())||!creationTime.equals(after.creationTime())))invalid=true;
            }catch(java.io.IOException|RuntimeException unavailable){invalid=true;}
            return invalid?incompleteTail():evidence.toString();
        }
    }

    private static File resolveLatestLogFile(Plugin plugin, File serverRoot) {
        if (serverRoot != null) {
            return new File(serverRoot, "logs/latest.log");
        }
        try {
            if (plugin != null && plugin.getDataFolder() != null) {
                File pluginsDir = plugin.getDataFolder().getAbsoluteFile().getParentFile();
                if (pluginsDir != null && pluginsDir.getParentFile() != null) {
                    return new File(pluginsDir.getParentFile(), "logs/latest.log");
                }
            }
        } catch (Throwable ignored) {}
        return new File("logs/latest.log");
    }

}
