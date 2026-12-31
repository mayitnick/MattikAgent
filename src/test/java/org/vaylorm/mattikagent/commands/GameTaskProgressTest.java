package org.vaylorm.mattikagent.commands;

import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.agent.ActionStep;

import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class GameTaskProgressTest {
    @Test void countsOnlyActualToolReceiptsAndShowsLatestFour() {
        var snapshot = GameTaskProgress.snapshot(List.of(
            new ActionStep("read_config","plugins/Example/one.yml",true,"secret output"),
            new ActionStep("grep_files","plugins/Example/two.yml",false,"secret output"),
            new ActionStep("edit_file","plugins/Example/two.yml",true,"secret output"),
            new ActionStep("execute_command","secret argument",true,"secret output"),
            new ActionStep("read_config","plugins/Example/three.yml",true,"secret output")));
        assertEquals(5,snapshot.total());
        assertEquals(4,snapshot.succeeded());
        assertEquals(1,snapshot.failed());
        assertEquals(4,snapshot.recent().size());
        assertTrue(snapshot.last().contains("three.yml"));
        assertFalse(snapshot.toString().contains("secret"));
    }
    @Test void neverPresentRawCommandsOrUnsafeTargets() {
        assertFalse(GameTaskProgress.label(new ActionStep("execute_command","op hidden",true,"secret")).contains("hidden"));
        assertFalse(GameTaskProgress.label(new ActionStep("grep_files","token=private",true,"secret")).contains("private"));
        assertEquals("",GameTaskProgress.filename("../hidden.yml"));
        assertEquals("item.yml",GameTaskProgress.filename("plugins/EI/items/item.yml"));
        assertEquals(0,GameTaskProgress.snapshot(List.of()).total());
    }

    @Test void actualStructuredToolResultsBecomeSafeObservations() {
        var r = new com.google.gson.JsonObject();
        r.addProperty("write_committed",true);
        r.addProperty("reload_verified",true);
        r.addProperty("output","api_key=SECRET");
        String fact = ActionStep.observationFrom("edit_file",r,true);
        assertTrue(fact.contains("перезагрузке"));
        assertTrue(fact.contains("Файл записан"));
        assertFalse(fact.contains("SECRET"));
        assertTrue(GameTaskProgress.label(new ActionStep("edit_file","plugins/EI/item.yml",true,"SECRET",fact)).contains("перезагрузке"));
        var q = new com.google.gson.JsonObject(); q.addProperty("total_matches",3);
        assertEquals("Совпадений: 3", ActionStep.observationFrom("grep_files",q,true));
        var read = new com.google.gson.JsonObject(); read.addProperty("lines_read",12);read.addProperty("total_lines",20);
        assertEquals("Прочитано строк: 12/20", ActionStep.observationFrom("read_config",read,true));
        var error = new com.google.gson.JsonObject();error.addProperty("error","api_key=SECRET");
        assertFalse(ActionStep.observationFrom("write_config",error,false).contains("SECRET"));
    }
    @Test void gameHudDoesNotEquateDispatchedCommandWithVerifiedOutcome() {
        var snapshot=GameTaskProgress.snapshot(List.of(
            new ActionStep("execute_command","ignored",true,"raw","Команда отправлена; эффект не проверен")));
        assertEquals(1,snapshot.evidence().unverified());
        assertEquals(0,snapshot.evidence().verified());
        assertTrue(snapshot.last().startsWith("? "));
        assertTrue(snapshot.counts().contains("без проверки: 1"));
        assertEquals("",GameTaskProgress.filename("plugins/MattikAgent/token.yml"));
    }

}
