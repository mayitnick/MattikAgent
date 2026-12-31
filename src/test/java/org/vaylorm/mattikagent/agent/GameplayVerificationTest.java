package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GameplayVerificationTest {
    private static final String V1="sha256:"+"a".repeat(64), V2="sha256:"+"b".repeat(64);
    private static final String EI="plugins/ExecutableItems/items/test.yml",
            DENIZEN="plugins/Denizen/scripts/test.dsc";
    private static JsonObject obj(Object... args) {
        var o=new JsonObject();
        for(int i=0;i<args.length;i+=2) {
            String key=(String)args[i];Object value=args[i+1];
            if(value instanceof Boolean b)o.addProperty(key,b);
            else o.addProperty(key,(String)value);
        }
        return o;
    }
    private static TaskCheckpointStore.Evidence evidence(String tool,JsonObject result,JsonObject args) {
        return new TaskCheckpointStore.Evidence(tool,args,result,true);
    }
    private static TaskCheckpointStore.Evidence write(String path,String version) {
        return evidence("edit_file",obj("path",path,"version",version,"write_committed",true),obj("path",path));
    }
    private static TaskCheckpointStore.Evidence validate(String path,String version,String status) {
        return evidence("validate_artifact",obj("path",path,"version",version,"validation_status",status),obj("path",path));
    }
    private static TaskCheckpointStore.Evidence read(String path,String version) {
        return evidence("read_config",obj("path",path,"version",version),obj("path",path));
    }
    private static TaskCheckpointStore.Evidence reload(String status,String command) {
        return evidence("execute_command",obj("command",command,"reload_verified",true,"reload_receipt","plugin report","verification_status",status),obj("command",command));
    }
    private static List<TaskCheckpointStore.Evidence> receipts(String path,String status,String command) {
        return List.of(write(path,V1), validate(path,V1,"PASS"), reload(status,command));
    }

    @Test void denizenAndUnicodeSkriptReadyOnlyForExactTypedScope() {
        var denizen=GameplayVerification.assess(receipts(DENIZEN,"DENIZEN_SCRIPTS_RELOAD_REPORTED","denizen reload scripts"));
        assertTrue(denizen.changed()); assertTrue(denizen.ready());
        assertEquals(List.of(DENIZEN),denizen.paths());
        assertFalse(GameplayVerification.assess(receipts(DENIZEN,"DENIZEN_SCRIPTS_RELOAD_REPORTED","denizen reload config")).ready());
        String name="1 ХАМЕЛЕОН (бета).sk";
        assertTrue(GameplayVerification.assess(receipts("plugins/Skript/scripts/"+name,"NAMED_SKRIPT_RELOAD_REPORTED","sk reload "+(char)34+name+(char)34)).ready());
        assertFalse(GameplayVerification.assess(receipts("plugins/Skript/scripts/"+name,"NAMED_SKRIPT_RELOAD_REPORTED","sk reload unrelated")).ready());
    }

    @Test void currentRevisionRequiresNewValidationAndReloadIncludingSameByteCommit() {
        var es=new ArrayList<>(receipts(EI,"EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        assertTrue(GameplayVerification.assess(es).ready());
        es.add(write(EI,V2));
        var pending=GameplayVerification.assess(es);
        assertFalse(pending.ready()); assertFalse(pending.canAcceptAdminConfirmation());
        es.add(validate(EI,V2,"PASS"));
        pending=GameplayVerification.assess(es);
        assertFalse(pending.ready()); assertTrue(pending.canAcceptAdminConfirmation());
        assertTrue(pending.recoveryHint().contains("ei reload"));
        es.add(reload("EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        assertTrue(GameplayVerification.assess(es).ready());
        es.add(write(EI,V2));
        assertFalse(GameplayVerification.assess(es).ready());
    }

    @Test void casePreservingCanonicalPathsDoNotCrossCertifyDistinctFiles() {
        String upper="plugins/Skript/scripts/One.sk", lower="plugins/Skript/scripts/one.sk";
        var es=new ArrayList<>(List.of(write(upper,V1),validate(upper,V1,"PASS"),
                reload("NAMED_SKRIPT_RELOAD_REPORTED","sk reload One")));
        assertTrue(GameplayVerification.assess(es).ready());
        es.add(read(lower,V2)); // known case-only collision, even without mutation
        var a=GameplayVerification.assess(es);
        assertFalse(a.ready()); assertTrue(a.recoveryHint().contains("ambiguous"));
        es.add(write(lower,V2));
        es.add(validate(lower,V2,"PASS"));
        es.add(reload("NAMED_SKRIPT_RELOAD_REPORTED","sk reload one"));
        a=GameplayVerification.assess(es);
        assertFalse(a.ready()); assertEquals(List.of(upper,lower),a.paths());
        var normalized=GameplayVerification.assess(List.of(write("plugins\\Skript\\scripts\\x\\..\\One.sk",V1),
                validate(upper,V1,"PASS"),reload("NAMED_SKRIPT_RELOAD_REPORTED","sk reload One")));
        assertTrue(normalized.ready()); assertEquals(List.of(upper),normalized.paths());
    }

    @Test void matchingBasenameInAnotherObservedFolderIsAmbiguous() {
        String p="plugins/Skript/scripts/a/shared.sk", q="plugins/Skript/scripts/b/shared.sk";
        var es=List.of(write(p,V1),validate(p,V1,"PASS"),read(q,V2),
                reload("NAMED_SKRIPT_RELOAD_REPORTED","sk reload shared"));
        var a=GameplayVerification.assess(es);
        assertFalse(a.ready()); assertTrue(a.recoveryHint().contains("ambiguous"));
    }

    @Test void unsupportedStaticSyntaxIsNotPassAndOnlyNamedSkriptRuntimeReportAllowsPreflight() {
        String p="plugins/Skript/scripts/script.sk";
        var noLoad=GameplayVerification.assess(List.of(write(p,V1),validate(p,V1,"UNSUPPORTED")));
        assertFalse(noLoad.ready()); assertTrue(noLoad.canAcceptAdminConfirmation());
        assertTrue(GameplayVerification.assess(List.of(write(p,V1),validate(p,V1,"UNSUPPORTED"),
                reload("NAMED_SKRIPT_RELOAD_REPORTED","sk reload script"))).ready());
        assertFalse(GameplayVerification.assess(List.of(write(DENIZEN,V1),validate(DENIZEN,V1,"UNSUPPORTED"),
                reload("DENIZEN_SCRIPTS_RELOAD_REPORTED","denizen reload scripts"))).ready());
    }

    @Test void newerObservedRevisionAndFailedValidationCannotBeHealedByReload() {
        var es=new ArrayList<>(receipts(EI,"EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        es.add(read(EI,V2));
        es.add(reload("EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        var a=GameplayVerification.assess(es);
        assertFalse(a.ready()); assertFalse(a.canAcceptAdminConfirmation());
        assertTrue(a.recoveryHint().contains("VERSION_CHANGED"));
        var error=new TaskCheckpointStore.Evidence("validate_artifact",obj("path",EI),
                obj("path",EI,"validation_status","FAIL","error_code","VERSION_CONFLICT"),false);
        a=GameplayVerification.assess(List.of(write(EI,V1),validate(EI,V1,"PASS"),error,
                reload("EXECUTABLEITEMS_RELOAD_REPORTED","ei reload")));
        assertFalse(a.ready());assertFalse(a.canAcceptAdminConfirmation());
    }

    @Test void pluginReportRequiresValidCommandAndRealTypedFields() {
        assertFalse(GameplayVerification.assess(receipts(EI,"EXECUTABLEITEMS_RELOAD_REPORTED","ei list")).ready());
        assertFalse(GameplayVerification.assess(List.of(write(EI,V1),validate(EI,V1,"PASS"),
                evidence("get_server_logs",obj("command","ei reload","reload_verified",true,
                        "reload_receipt","plugin report","verification_status","EXECUTABLEITEMS_RELOAD_REPORTED"),obj()))).ready());
        assertFalse(GameplayVerification.assess(List.of(write(EI,V1),validate(EI,V1,"PASS"),
                evidence("execute_command",obj("command","ei reload","reload_verified","true",
                        "reload_receipt","plugin report","verification_status","EXECUTABLEITEMS_RELOAD_REPORTED"),obj()))).ready());
    }

    @Test void successfulDeleteIsSeparateUnverifiedUnloadNotAValidatedArtifact() {
        var es=new ArrayList<>(receipts(EI,"EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        es.add(evidence("delete_file",obj("deleted_path",EI),obj("path",EI)));
        es.add(reload("EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        var a=GameplayVerification.assess(es);
        assertTrue(a.changed()); assertFalse(a.ready()); assertFalse(a.canAcceptAdminConfirmation());
        assertTrue(a.deletionOnly());
        assertTrue(a.recoveryHint().contains("unload not verified"));
        es.add(write(EI,V2));es.add(validate(EI,V2,"PASS"));es.add(reload("EXECUTABLEITEMS_RELOAD_REPORTED","ei reload"));
        assertTrue(GameplayVerification.assess(es).ready());
    }

    @Test void oldUntypedWriteCannotSilentlyDisappearOrBeConfirmed() {
        var a=GameplayVerification.assess(List.of(write(EI,"v1"),validate(EI,"v1","PASS"),
                reload("EXECUTABLEITEMS_RELOAD_REPORTED","ei reload")));
        assertTrue(a.changed());assertFalse(a.ready());assertFalse(a.canAcceptAdminConfirmation());
        assertTrue(a.recoveryHint().contains("UNKNOWN_VERSION"));
    }
    @Test void namedReloadRecoveryHintUsesActualSkriptUnquotedSpaceJoining() {
        String p="plugins/Skript/scripts/3 discord_report.sk";
        var a=GameplayVerification.assess(List.of(write(p,V1),validate(p,V1,"UNSUPPORTED")));
        assertFalse(a.ready());assertTrue(a.recoveryHint().contains("sk reload 3 discord_report.sk"));
        assertFalse(a.recoveryHint().contains("sk reload \""));
    }

}
