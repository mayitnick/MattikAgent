package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactVerificationLedgerTest {
    private static final String V="sha256:"+"a".repeat(64);
    private static JsonObject obj(Object... args) {
        var o=new JsonObject();
        for(int i=0;i<args.length;i+=2) {
            if(args[i+1] instanceof Boolean b)o.addProperty((String)args[i],b);
            else o.addProperty((String)args[i],(String)args[i+1]);
        }
        return o;
    }
    private static void write(ArtifactVerificationLedger l,String path) {
        l.record("write_config",obj("path",path),obj("path",path,"version",V,"write_committed",true),true);
    }
    private static void validate(ArtifactVerificationLedger l,String path,String state) {
        l.record("validate_artifact",obj("path",path),obj("path",path,"version",V,"validation_status",state),true);
    }
    private static void reload(ArtifactVerificationLedger l,String status,String command) {
        l.record("execute_command",obj("command",command),obj("command",command,"reload_verified",true,
                "reload_receipt","reported","verification_status",status),true);
    }

    @Test void summariesDistinguishGlobalPluginReportNamedReloadAndStaticUnsupported() {
        var l=new ArtifactVerificationLedger();
        String ei="plugins/ExecutableItems/items/x.yml", dz="plugins/Denizen/scripts/x.dsc", sk="plugins/Skript/scripts/Скрипт.sk";
        write(l,ei);write(l,dz);write(l,sk);
        validate(l,ei,"PASS");validate(l,dz,"PASS");validate(l,sk,"UNSUPPORTED");
        assertTrue(l.check().supported());
        reload(l,"EXECUTABLEITEMS_RELOAD_REPORTED","ei reload");
        reload(l,"DENIZEN_SCRIPTS_RELOAD_REPORTED","denizen reload scripts");
        reload(l,"NAMED_SKRIPT_RELOAD_REPORTED","sk reload \"Скрипт.sk\"");
        assertTrue(l.gameplayAssessment().ready());
        String summary=l.summary();
        assertTrue(summary.contains("2 статически проверено"));
        assertTrue(summary.contains("1 без доступного валидатора"));
        assertTrue(summary.contains("EI (глобальный) — 1"));
        assertTrue(summary.contains("Denizen (глобальный) — 1"));
        assertTrue(summary.contains("Skript (по имени) — 1"));
        assertTrue(summary.contains("не подтверждают загрузку отдельного файла"));
    }

    @Test void embeddedReloadUsesSameScopeAsSeparateCommand() {
        var l=new ArtifactVerificationLedger();String p="plugins/ExecutableItems/items/x.yml";
        l.record("write_config",obj("path",p,"reload_command","ei reload"),obj("path",p,"version",V,
                "write_committed",true,"reload_verified",true,"reload_receipt","reported",
                "reload_command","ei reload","reload_status","EXECUTABLEITEMS_RELOAD_REPORTED"),true);
        validate(l,p,"PASS");
        assertTrue(l.gameplayAssessment().ready());
    }

    @Test void deletionIsHonestDiskOnlyEvidenceAndStaticLedgerRemainsCompatible() {
        var l=new ArtifactVerificationLedger();String p="plugins/Skript/scripts/x.sk";
        write(l,p);validate(l,p,"UNSUPPORTED");
        l.record("delete_file",obj("path",p),obj("deleted_path",p),true);
        assertTrue(l.check().supported());assertTrue(l.summary().isBlank());
        assertTrue(l.gameplayAssessment().changed());assertFalse(l.gameplayAssessment().ready());
        assertTrue(l.gameplayAssessment().recoveryHint().contains("unload"));
    }

    @Test void typedReloadNeverMakesUnvalidatedFileStaticPass() {
        var l=new ArtifactVerificationLedger();String p="plugins/ExecutableItems/items/x.yml";
        write(l,p);reload(l,"EXECUTABLEITEMS_RELOAD_REPORTED","ei reload");
        assertFalse(l.check().supported());assertFalse(l.gameplayAssessment().ready());
        validate(l,p,"FAIL");
        assertFalse(l.check().supported());assertFalse(l.gameplayAssessment().canAcceptAdminConfirmation());
    }
    @Test void uncertainOptionalReloadDoesNotEraseCommittedWrite() {
        var l=new ArtifactVerificationLedger();String p="plugins/ExecutableItems/items/x.yml";
        l.record("edit_file",obj("path",p),obj("path",p,"version",V,"write_committed",true,
                "reload_outcome_unknown",true),false);
        var a=l.gameplayAssessment();
        assertTrue(a.changed());assertFalse(a.ready());assertFalse(a.canAcceptAdminConfirmation());
        l.record("read_config",obj("path",p),obj("path",p,"version",V),true);
        assertFalse(l.check().supported());
        validate(l,p,"PASS");
        assertTrue(l.check().supported());assertTrue(l.gameplayAssessment().canAcceptAdminConfirmation());
        assertFalse(l.gameplayAssessment().ready());
    }

}
