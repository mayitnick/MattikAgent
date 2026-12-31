package org.vaylorm.mattikagent.tools.impl;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CommandDispatchOutcomeTest {
    @Test void queuedCallbackCannotExecuteAfterWaiterTimesOut() {
        AtomicInteger mutations = new AtomicInteger();
        var dispatch = new ExecuteCommandTool.QueuedDispatch<>(() -> mutations.incrementAndGet());
        var failure = assertThrows(ExecuteCommandTool.DispatchFailure.class, () -> dispatch.await(1, TimeUnit.MILLISECONDS));
        assertEquals(ExecuteCommandTool.DispatchStatus.NOT_EXECUTED, failure.status());
        dispatch.run(); assertEquals(0, mutations.get());
        var json = ExecuteCommandTool.failedResult("synthetic", failure);
        assertFalse(json.get("outcome_unknown").getAsBoolean()); assertFalse(json.get("retryable").getAsBoolean());
    }
    @Test void startedCallbackTimeoutReportsUnknownRatherThanNotExecuted() throws Exception {
        var entered = new CountDownLatch(1); var done = new CountDownLatch(1); AtomicInteger mutations = new AtomicInteger();
        var dispatch = new ExecuteCommandTool.QueuedDispatch<>(() -> { entered.countDown(); done.await(); return mutations.incrementAndGet(); });
        Thread worker = new Thread(dispatch); worker.start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            var failure = assertThrows(ExecuteCommandTool.DispatchFailure.class, () -> dispatch.await(1, TimeUnit.MILLISECONDS));
            assertEquals(ExecuteCommandTool.DispatchStatus.UNKNOWN, failure.status());
            var json = ExecuteCommandTool.failedResult("synthetic", failure); assertTrue(json.get("outcome_unknown").getAsBoolean()); assertFalse(json.get("retryable").getAsBoolean());
        } finally { done.countDown(); worker.join(2000); }
        assertEquals(1, mutations.get());
    }
    @Test void rejectedDispatchHasErrorAndLegacyAdapterThrows() {
        var outcome = new ExecuteCommandTool.DispatchOutcome(false, "", "unrelated server log");
        var json = ExecuteCommandTool.asResult("synthetic", outcome);
        assertFalse(json.get("success").getAsBoolean()); assertEquals("COMMAND_REJECTED", json.get("error_code").getAsString());
        assertEquals("", json.get("output").getAsString()); assertEquals("unrelated server log", json.get("unattributed_server_log_tail").getAsString());
        assertFalse(json.get("verified").getAsBoolean());
        assertEquals(ExecuteCommandTool.DispatchStatus.REJECTED, assertThrows(ExecuteCommandTool.DispatchFailure.class, outcome::requireDispatchedOutput).status());
    }
    @Test void acceptedDispatchAndOutputAreNotVerification() throws Exception {
        var outcome = new ExecuteCommandTool.DispatchOutcome(true, "response", ""); var json = ExecuteCommandTool.asResult("synthetic", outcome);
        assertTrue(json.get("success").getAsBoolean()); assertTrue(json.get("output_captured").getAsBoolean()); assertFalse(json.get("verified").getAsBoolean());
        assertEquals("DISPATCHED_UNVERIFIED", json.get("command_status").getAsString()); assertEquals("response", outcome.requireDispatchedOutput());
    }
    @Test void exceptionFromStartedCommandIsUnknown() {
        var dispatch = new ExecuteCommandTool.QueuedDispatch<>(() -> { throw new IllegalStateException("synthetic"); }); dispatch.run();
        assertEquals(ExecuteCommandTool.DispatchStatus.UNKNOWN, assertThrows(ExecuteCommandTool.DispatchFailure.class,
                () -> dispatch.await(1, TimeUnit.SECONDS)).status());
    }
    @Test void exactNamedSkriptReloadReceiptIsEvidenceButNotGeneralSemanticVerification() {
        String start = "[17:29:52] [Server thread/INFO]: [Skript] Reloading reactlab.sk...\n";
        String success = "[17:29:52] [Server thread/INFO]: Successfully reloaded reactlab.sk. (81ms)";
        var receipt = ExecuteCommandTool.asResult("sk reload reactlab", new ExecuteCommandTool.DispatchOutcome(true, "", start + success));
        assertTrue(receipt.get("reload_verified").getAsBoolean());
        assertFalse(receipt.get("verified").getAsBoolean());
        assertEquals("NAMED_SKRIPT_RELOAD_REPORTED", receipt.get("verification_status").getAsString());
        assertFalse(ExecuteCommandTool.asResult("sk reload other", new ExecuteCommandTool.DispatchOutcome(true, "", start + success)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("sk reload reactlab", new ExecuteCommandTool.DispatchOutcome(true, "", success)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("sk reload reactlab", new ExecuteCommandTool.DispatchOutcome(true, "", start + "[17:29:52] [Server thread/ERROR]: failed\n" + success)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("sk reload reactlab", new ExecuteCommandTool.DispatchOutcome(false, "", start + success)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("sk reload all", new ExecuteCommandTool.DispatchOutcome(true, "", start + success)).has("reload_verified"));
    }

    @Test void exactExpectedOutputOnlyMatchesSenderOrFreshServerThreadLine() {
        var ok = ExecuteCommandTool.asResult("reactlab", new ExecuteCommandTool.DispatchOutcome(true, "", "[17:29:55] [Server thread/INFO]: REACT-SKRIPT-8412"), "REACT-SKRIPT-8412");
        assertTrue(ok.get("expected_output_observed").getAsBoolean());
        assertFalse(ok.get("verified").getAsBoolean());
        assertEquals("fresh_server_thread_log", ok.get("output_evidence_source").getAsString());
        var sender = ExecuteCommandTool.asResult("reactlab", new ExecuteCommandTool.DispatchOutcome(true, "REACT-SKRIPT-8412", ""), "REACT-SKRIPT-8412");
        assertEquals("command_sender", sender.get("output_evidence_source").getAsString());
        assertFalse(ExecuteCommandTool.asResult("reactlab", new ExecuteCommandTool.DispatchOutcome(true, "prefix REACT-SKRIPT-8412", "[17:29:55] [Async Chat Thread/INFO]: REACT-SKRIPT-8412"), "REACT-SKRIPT-8412").get("expected_output_observed").getAsBoolean());
        assertFalse(ExecuteCommandTool.asResult("reactlab", new ExecuteCommandTool.DispatchOutcome(false, "REACT-SKRIPT-8412", ""), "REACT-SKRIPT-8412").has("expected_output_observed"));
    }
    @Test void fileReloadUsesSameEvidenceAsExplicitCommandButLegacyDispatchStaysUnverified() {
        var args = new com.google.gson.JsonObject(); args.addProperty("reload_command", "sk reload reactlab");
        var result = new com.google.gson.JsonObject(); result.addProperty("write_committed", true);
        var dispatcher = new org.vaylorm.mattikagent.tools.ServerCommandDispatcher() {
            public String dispatch(String command) { return ""; }
            @Override public Receipt dispatchWithEvidence(String command) {
                return new Receipt("", "[17:29:52] [Server thread/INFO]: [Skript] Reloading reactlab.sk...\n[17:29:52] [Server thread/INFO]: Successfully reloaded reactlab.sk. (81ms)");
            }
        };
        ReloadResult.record(args, result, dispatcher);
        assertTrue(result.get("write_committed").getAsBoolean());
        assertTrue(result.get("reload_verified").getAsBoolean());
        assertEquals("NAMED_SKRIPT_RELOAD_REPORTED", result.get("reload_status").getAsString());
        var old = new com.google.gson.JsonObject(); ReloadResult.record(args, old, command -> "OK");
        assertFalse(old.get("reload_verified").getAsBoolean());
    }

    @Test void executableItemsReloadRequiresExactFreshReceipt() {
        String start = "[17:45:31] [Server thread/INFO]: ExecutableItems Reloading...\n";
        String count = "[17:45:31] [Folia Async Scheduler Thread #2/INFO]: ExecutableItems Amount of Executable Items configurations loaded: 6\n";
        String end = "[17:45:31] [Folia Async Scheduler Thread #2/INFO]: ExecutableItems Successfully reloaded !";
        var receipt = new ExecuteCommandTool.DispatchOutcome(true, "", start+count+end);
        var r = ExecuteCommandTool.asResult("ei reload", receipt);
        assertTrue(r.get("reload_verified").getAsBoolean());
        assertFalse(r.get("verified").getAsBoolean());
        assertEquals("EXECUTABLEITEMS_RELOAD_REPORTED", r.get("verification_status").getAsString());
        assertFalse(ExecuteCommandTool.asResult("other reload", receipt).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("ei reload", new ExecuteCommandTool.DispatchOutcome(true, "", count+end)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("ei reload", new ExecuteCommandTool.DispatchOutcome(true, "", start+end)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("ei reload", new ExecuteCommandTool.DispatchOutcome(true, "", start+count+"[17:45:31] [Server thread/WARN]: failure\n"+end)).has("reload_verified"));
    }
    @Test void denizenReceiptRejectsReportedErrorsAndUnattributedSuccess() {
        String success="Denizen/scripts/... reloaded from disk to memory.";
        String oldCommand="'/denizen reload scripts' is the old way of doing things ... use '/ex reload' instead!";
        var valid=ExecuteCommandTool.asResult("denizen reload scripts",new ExecuteCommandTool.DispatchOutcome(true,success+"\n"+oldCommand,""));
        assertTrue(valid.get("reload_verified").getAsBoolean());
        assertEquals("DENIZEN_SCRIPTS_RELOAD_REPORTED",valid.get("verification_status").getAsString());
        assertFalse(valid.get("verified").getAsBoolean());
        var failed=ExecuteCommandTool.asResult("denizen reload scripts",new ExecuteCommandTool.DispatchOutcome(true,success+"\nThere was an error loading your scripts, check the console for details!",""));
        assertFalse(failed.has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("denizen reload scripts",new ExecuteCommandTool.DispatchOutcome(true,"",success)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("denizen reload config",new ExecuteCommandTool.DispatchOutcome(true,success,"")).has("reload_verified"));
    }

    @Test void quotedUnicodeNamedSkriptRequiresExactName() {
        String name="1 ХАМЕЛЕОН - способности (тест).sk";
        String command="sk reload "+(char)34+name+(char)34;
        String output="Successfully reloaded "+name+". (81ms)";
        var valid=ExecuteCommandTool.asResult(command,new ExecuteCommandTool.DispatchOutcome(true,output,""));
        assertTrue(valid.get("reload_verified").getAsBoolean());
        assertFalse(ExecuteCommandTool.asResult("sk reload all",new ExecuteCommandTool.DispatchOutcome(true,output,"")).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("sk reload other",new ExecuteCommandTool.DispatchOutcome(true,output,"")).has("reload_verified"));
    }
    @Test void delayedEiCompletionBeyondOldWindowRetainsExactScopedReceipt() {
        String start="[00:19:57] [Server thread/INFO]: ExecutableItems Reloading...\n";
        String count="[00:19:58] [Folia Async Scheduler Thread #3/INFO]: ExecutableItems Amount of Executable Items configurations loaded: 217\n";
        String end="[00:19:58] [Folia Async Scheduler Thread #3/INFO]: ExecutableItems Successfully reloaded !";
        long began=System.nanoTime();
        AtomicInteger polls=new AtomicInteger();
        String tail=ExecuteCommandTool.awaitEiReloadTail("ei reload","",()-> {
            polls.incrementAndGet();
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began)>=900?start+start+count+end:start+start;
        },2500);
        assertTrue(polls.get()>1);
        var receipt=ExecuteCommandTool.asResult("ei reload",new ExecuteCommandTool.DispatchOutcome(true,"",tail));
        assertTrue(receipt.get("reload_verified").getAsBoolean());
        assertFalse(receipt.get("verified").getAsBoolean());
        String differentStart=start.replace("00:19:57","00:19:58");
        assertFalse(ExecuteCommandTool.asResult("ei reload",new ExecuteCommandTool.DispatchOutcome(true,"",start+differentStart+count+end)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("ei reload",new ExecuteCommandTool.DispatchOutcome(true,"",start+count+end.replace("#3","#4"))).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("ei reload",new ExecuteCommandTool.DispatchOutcome(true,"",count+end)).has("reload_verified"));
        assertFalse(ExecuteCommandTool.asResult("ei reload",new ExecuteCommandTool.DispatchOutcome(true,"",start+"[00:19:58] [Server thread/ERROR]: failed\n"+count+end)).has("reload_verified"));
    }
}
