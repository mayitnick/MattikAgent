package org.vaylorm.mattikagent.tools.impl;

import org.bukkit.command.ConsoleCommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ScopedReloadObservationTest {
    @TempDir Path temp;
    private static final String EI_START="[00:01:00] [Server thread/INFO]: ExecutableItems Reloading...\n";
    private static final String EI_COUNT="[00:01:01] [Folia Async Scheduler Thread #3/INFO]: ExecutableItems Amount of Executable Items configurations loaded: 2\n";
    private static final String EI_DONE="[00:01:01] [Folia Async Scheduler Thread #3/INFO]: ExecutableItems Successfully reloaded !\n";
    private static final String SK_START="[00:01:00] [Server thread/INFO]: [Skript] Reloading report.sk...\n";
    private static final String SK_DONE="[00:01:01] [Server thread/INFO]: Successfully reloaded report.sk. (81ms)\n";

    private Path log()throws Exception {Path file=temp.resolve("latest.log");Files.writeString(file,"before\n");return file;}
    private static void append(Path p,String value)throws Exception {Files.writeString(p,value,StandardOpenOption.APPEND);}
    private static boolean verified(String command,String sender,String tail){
        return ExecuteCommandTool.asResult(command,new ExecuteCommandTool.DispatchOutcome(true,sender,tail)).has("reload_verified");
    }

    @Test void cursorKeepsScopedReceiptAfterLargeUnrelatedNoiseAcrossPolls()throws Exception{
        Path file=log();var epoch=ExecuteCommandTool.LogEpoch.capture(file.toFile(),"ei reload","");
        append(file,EI_START+"[00:01:00] [Server thread/WARN]: [OtherPlugin] unrelated noisy diagnostic\n".repeat(220));
        assertFalse(verified("ei reload","",epoch.read()));
        append(file,EI_COUNT+EI_DONE.substring(0,EI_DONE.length()-5));
        assertFalse(verified("ei reload","",epoch.read()),"partial line is not a receipt");
        append(file,EI_DONE.substring(EI_DONE.length()-5));
        String evidence=epoch.read();
        assertTrue(verified("ei reload","",evidence));
        assertFalse(evidence.contains("unrelated noisy diagnostic"));
        assertTrue(evidence.length()<1000);
        assertEquals(evidence,epoch.read(),"same cursor does not duplicate evidence");
    }
    @Test void namedSkriptSeparatesOtherPluginWarningFromTargetFailure(){
        String unrelated="[00:01:00] [Server thread/WARN]: [OtherPlugin] unrelated\n";
        String failure="[00:01:01] [Server thread/WARN]: [Skript] Failed to load report.sk\n";
        assertTrue(verified("sk reload report","",SK_START+unrelated+SK_DONE));
        assertFalse(verified("sk reload report","",SK_START+SK_DONE+failure),"contradiction after terminal is not ignored");
        assertFalse(verified("sk reload report","Error: failed to load report.sk\nSuccessfully reloaded report.sk. (81ms)",""));
        assertFalse(verified("sk reload report","Successfully reloaded report.sk. (81ms)",failure));
        assertFalse(verified("sk reload other","",SK_START+SK_DONE));
        assertFalse(verified("sk reload all","",SK_START+SK_DONE));
    }
    @Test void eiDoesNotCertifyConcurrentOrContradictoryReload(){
        String failure="[00:01:01] [Server thread/ERROR]: [ExecutableItems] Failed to load item\n";
        assertFalse(verified("ei reload","",EI_START+EI_COUNT+EI_DONE+failure));
        assertFalse(verified("ei reload","",EI_START+EI_COUNT+EI_DONE+EI_START.replace("00:01:00","00:01:02")));
        assertFalse(verified("ei reload","",EI_COUNT+EI_DONE));
    }
    @Test void denizenRequiresSenderAndRejectsLateError(){
        String receipt="Denizen/scripts/... reloaded from disk to memory.";
        assertTrue(verified("denizen reload scripts",receipt,"[00:01:01] [Server thread/WARN]: [OtherPlugin] unrelated"));
        assertFalse(verified("denizen reload scripts","", "[00:01:01] [Server thread/INFO]: "+receipt));
        assertFalse(verified("denizen reload scripts",receipt,"[00:01:01] [Server thread/ERROR]: [Denizen] error loading your scripts"));
    }
    @Test void rotationAndScanCapAreNotProof()throws Exception{
        Path file=log();var epoch=ExecuteCommandTool.LogEpoch.capture(file.toFile(),"ei reload","");
        append(file,EI_START);epoch.read();
        Files.move(file,temp.resolve("old.log"));
        Files.writeString(file,EI_COUNT+EI_DONE+" ".repeat(100));
        assertFalse(verified("ei reload","",epoch.read()));
        assertTrue(epoch.read().contains("observation incomplete"));
        var second=ExecuteCommandTool.LogEpoch.capture(file.toFile(),"ei reload","");
        append(file,"x".repeat(270*1024)+"\n"+EI_START+EI_COUNT+EI_DONE);
        assertTrue(second.read().contains("observation incomplete"));
        assertFalse(verified("ei reload","",second.read()));
    }
    @Test void preDispatchAndPartialOldLineCannotProduceFreshReceipt()throws Exception{
        Path file=temp.resolve("latest.log");Files.writeString(file,SK_START+SK_DONE+"[old partial");
        var epoch=ExecuteCommandTool.LogEpoch.capture(file.toFile(),"sk reload report","");
        append(file,"] "+SK_DONE);assertFalse(verified("sk reload report","",epoch.read()));
        append(file,SK_START+SK_DONE);assertTrue(verified("sk reload report","",epoch.read()));
    }
    @Test void allReloadStillUnverifiedAndExpectedMarkerIsExact(){
        var r=ExecuteCommandTool.asResult("sk reload all",new ExecuteCommandTool.DispatchOutcome(true,"",""));
        assertEquals("DISPATCHED_UNVERIFIED",r.get("command_status").getAsString());
        assertFalse(r.get("verified").getAsBoolean());
        assertFalse(r.has("reload_verified"));
        var marker=ExecuteCommandTool.asResult("test",new ExecuteCommandTool.DispatchOutcome(true,"","[00:01:01] [Server thread/INFO]: exact"),"exact");
        assertTrue(marker.get("expected_output_observed").getAsBoolean());
        assertFalse(marker.get("verified").getAsBoolean());
    }
    @Test void senderCaptureIsBoundedAndTruncatedCannotCertify(){
        AtomicInteger delivered=new AtomicInteger();
        ConsoleCommandSender delegate=(ConsoleCommandSender)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{ConsoleCommandSender.class},(p,m,a)->{if(m.getName().equals("sendMessage"))delivered.incrementAndGet();return null;});
        var sender=new CapturingConsoleSender(delegate);
        sender.sendMessage("Successfully reloaded report.sk. (81ms)");
        sender.sendMessage("x".repeat(100000));
        sender.sendMessage("Error: failed to load report.sk");
        assertEquals(3,delivered.get(),"forwarding unchanged");
        String captured=sender.getOutputJoined();
        assertTrue(captured.length()<17000);
        assertTrue(captured.contains("output truncated"));
        assertFalse(verified("sk reload report",captured,""));
    }

    @Test void namedFailureIncludesUntypedDiagnosticAndCannotCertifySuccess()throws Exception{
        Path file=log();var epoch=ExecuteCommandTool.LogEpoch.capture(file.toFile(),"sk reload report","");
        append(file,SK_START+"[00:01:00] [Server thread/INFO]: Line 1: (report.sk)\n"
                +"[00:01:00] [Server thread/INFO]:     Unknown type 'текст'\n"
                +"[00:01:00] [Server thread/INFO]:     Line: command /report <текст>:\n"
                +"[00:01:01] [Server thread/INFO]:     Encountered 1 error while reloading report.sk! (10ms)\n");
        String scoped=epoch.read();
        var result=ExecuteCommandTool.asResult("sk reload report",new ExecuteCommandTool.DispatchOutcome(true,"",scoped,epoch.nearbyContext(),"BOUNDED_WINDOW"));
        assertTrue(scoped.contains("Unknown type"));
        assertFalse(result.has("reload_verified"));
        assertEquals("TARGET_REPORTED_ERROR",result.get("reload_observation_status").getAsString());
        assertTrue(result.get("command_diagnostic").getAsString().contains("Unknown type 'текст'"));
        assertTrue(result.get("reload_error").getAsString().contains("Encountered 1 error"));
    }

    @Test void genericObservationsAreBoundedRedactedAndNotProof()throws Exception{
        Path file=log();var epoch=ExecuteCommandTool.LogEpoch.capture(file.toFile(),"custom_command","");
        append(file,"[00:01:00] [Server thread/INFO]: begin-command\n"
                +"[00:01:00] [Async/INFO]: Authorization: Bearer verysecret123\n"
                +"[00:01:00] [Async/INFO]: nearby noise\n".repeat(400)
                +"[00:01:01] [Async/INFO]: final diagnostic\n");
        String scoped=epoch.read(), context=epoch.nearbyContext();
        assertTrue(context.contains("begin-command"));assertTrue(context.contains("final diagnostic"));
        assertFalse(context.contains("verysecret123"));assertTrue(epoch.nearbyTruncated());
        assertTrue(context.length()<13*1024);
        var result=ExecuteCommandTool.asResult("custom_command",new ExecuteCommandTool.DispatchOutcome(true,"",scoped,context,"CONTEXT_TRUNCATED"));
        assertFalse(result.get("verified").getAsBoolean());assertFalse(result.get("output_captured").getAsBoolean());
        assertTrue(result.get("nearby_server_log_context").getAsString().contains("final diagnostic"));
    }

    @Test void delayedGenericOutputIsObservedWithoutSecondDispatch(){
        long start=System.nanoTime();
        String tail=ExecuteCommandTool.awaitGenericObservation(()->"immediate acknowledgement",
                ()->(System.nanoTime()-start)>java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(300)?"delayed diagnostic":"",900);
        assertEquals("delayed diagnostic",tail);
    }
}
