package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class ReActProgressGuardTest {
    private static JsonObject object(Object... values) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < values.length; i += 2) {
            String key = (String) values[i];
            Object v = values[i + 1];
            if (v instanceof Boolean b) o.addProperty(key, b);
            else if (v instanceof Number n) o.addProperty(key, n);
            else o.addProperty(key, String.valueOf(v));
        }
        return o;
    }

    @Test
    void detectsUnchangedNonAdjacentCycle() {
        ReActProgressGuard guard = new ReActProgressGuard();
        ReActProgressGuard.Decision last = null;
        for (String p : List.of("a.yml", "b.yml", "c.yml", "a.yml", "b.yml", "c.yml")) {
            last = guard.record("read_config", object("path", p), object("success", true, "content", p), true);
        }
        assertNotNull(last);
        assertTrue(last.stop());
        assertTrue(last.hasHint());
    }

    @Test
    void canonicalArgumentsAndNormalizedResultIgnoreFieldOrderAndTiming() {
        ReActProgressGuard guard = new ReActProgressGuard();
        JsonObject args = object("path", "config.yml", "offset", 1);
        for (int i = 0; i < 3; i++) {
            assertFalse(guard.record("read_config", args,
                    object("success", true, "content", "a\r\n", "duration_ms", i), true).stop());
        }
        assertTrue(guard.record("read_config", object("offset", 1, "path", "config.yml"),
                object("timestamp", "only diagnostic", "content", "a\n", "success", true), true).stop());
    }

    @Test
    void legitimateChangingObservationsAndDistinctReadsContinue() {
        ReActProgressGuard guard = new ReActProgressGuard();
        for (int i = 0; i < 40; i++) {
            assertFalse(guard.record("get_server_logs", object("path", "latest.log"),
                    object("success", true, "content", "new line " + i), true).stop());
        }
        for (int i = 0; i < 40; i++) {
            assertFalse(guard.record("read_config", object("path", "file" + i + ".yml"),
                    object("success", true, "content", "same text"), true).stop());
        }
    }

    @Test
    void successfulWriteOpensNewReadEpochAndVerificationCanRepeat() {
        ReActProgressGuard guard = new ReActProgressGuard();
        JsonObject args = object("path", "config.yml");
        JsonObject result = object("success", true, "content", "value: 1");
        for (int i = 0; i < 3; i++) assertFalse(guard.record("read_config", args, result, true).stop());
        assertFalse(guard.record("write_config", object("path", "config.yml", "content", "value: 2"),
                object("success", true, "path", "config.yml", "backup_file", "backup-id"), true).stop());
        assertFalse(guard.beforeCall("read_config", args).block());
        ReActProgressGuard.Decision check = guard.record("read_config", args, result, true);
        assertEquals(1, check.repeatCount());
        assertFalse(check.stop());
    }

    @Test
    void repeatedDeterministicMutationFailuresBlockExactRetryButAllowCorrection() {
        ReActProgressGuard guard = new ReActProgressGuard();
        JsonObject broken = object("path", "config.yml", "content", "bad");
        JsonObject fail = object("success", false, "write_committed", false, "error", "Invalid JSON");
        assertFalse(guard.beforeCall("write_config", broken).block());
        assertFalse(guard.record("write_config", broken, fail, false).stop());
        assertFalse(guard.beforeCall("write_config", broken).block());
        guard.record("write_config", object("content", "bad", "path", "config.yml"), fail, false);
        assertTrue(guard.beforeCall("write_config", broken).block());
        JsonObject corrected = object("path", "config.yml", "content", "good");
        assertFalse(guard.beforeCall("write_config", corrected).block());
        guard.record("write_config", corrected, object("success", true, "write_committed", true, "path", "config.yml", "version", "sha256:" + "a".repeat(64)), true);
        assertFalse(guard.beforeCall("write_config", broken).block());
    }

    @Test
    void unknownMutationOutcomeIsNotAutomaticallyRetriedEvenAfterRead() {
        ReActProgressGuard guard = new ReActProgressGuard();
        JsonObject args = object("command", "example reload");
        guard.record("execute_command", args, object("success", false, "outcome_unknown", true), false);
        assertTrue(guard.beforeCall("execute_command", args).block());
        JsonObject readArgs = object("path", "latest.log");
        assertFalse(guard.beforeCall("get_server_logs", readArgs).block());
        guard.record("get_server_logs", readArgs, object("success", true, "content", "no confirmation"), true);
        assertTrue(guard.beforeCall("execute_command", args).block());
        assertFalse(guard.checkCompletion("Плагин перезагружен.").supported());
    }

    @Test
    void cancelledBeforeStartIsDefiniteFailureNotUnknown() {
        ReActProgressGuard guard = new ReActProgressGuard();
        JsonObject args = object("command", "example reload");
        guard.record("execute_command", args, object("success", false, "outcome", "cancelled_before_start", "error", "timeout"), false);
        assertFalse(guard.beforeCall("execute_command", args).block());
    }

    @Test
    void hardLimitsBlindMissingFilesAndMalformedMutations() {
        ReActProgressGuard guard = new ReActProgressGuard();
        for (int i = 0; i < 7; i++) assertFalse(guard.record("read_config", object("path", "missing-" + i + ".yml"),
                object("success", false, "error", "not found"), false).stop());
        assertTrue(guard.record("read_config", object("path", "missing-last.yml"), object("success", false, "error", "not found"), false).stop());
        ReActProgressGuard writes = new ReActProgressGuard();
        for (int i = 0; i < 5; i++) assertFalse(writes.record("write_config", object("path", "bad-" + i),
                object("success", false, "error", "Malformed JSON"), false).stop());
        assertTrue(writes.record("edit_file", new JsonObject(), object("success", false, "error", "Malformed JSON"), false).stop());
    }

    @Test
    void noEvidenceRejectsConcreteClaimsButNotAdviceOrExample() {
        ReActProgressGuard guard = new ReActProgressGuard();
        assertFalse(guard.checkCompletion("Я создал конфиг.").supported());
        assertFalse(guard.checkCompletion("Файл создан.").supported());
        assertFalse(guard.checkCompletion("I created the configuration file.").supported());
        assertFalse(guard.checkCompletion("Я исправил ошибку.").supported());
        assertFalse(guard.checkCompletion("Готово, исправила!").supported());
        assertFalse(guard.checkCompletion("Server restarted.").supported());
        assertTrue(guard.checkCompletion("Создай конфиг через редактор. Вот пример кода:\n```yaml\nfile: created\n```").supported());
        assertTrue(guard.checkCompletion("Не создал файл: не хватает сведений.").supported());
        assertTrue(guard.checkCompletion("Если файл создан, проверь его синтаксис.").supported());
        assertTrue(guard.checkCompletion("Here's a poem about a fox.").supported());
    }

    @Test
    void mutationEvidenceDistinguishesWrittenCreatedVerifiedAndReloaded() {
        ReActProgressGuard guard = new ReActProgressGuard();
        guard.record("write_config", object("path", "config.yml"),
                object("success", true, "path", "config.yml", "created", true, "reload_executed", true), true);
        assertTrue(guard.checkCompletion("Файл создан и записан.").supported());
        assertTrue(guard.checkCompletion("Файл создан, но плагин не перезагружен.").supported());
        assertFalse(guard.checkCompletion("Плагин перезагружен.").supported());
        assertFalse(guard.checkCompletion("Проверил, что всё работает.").supported());
        guard.record("execute_command", object("command", "ei reload"),
                object("success", true, "command", "ei reload", "reload_verified", true, "reload_receipt", "reported",
                        "verification_status", "EXECUTABLEITEMS_RELOAD_REPORTED"), true);
        assertFalse(guard.checkCompletion("Проверил, что всё работает.").supported());
        guard.record("execute_command", object("command", "verified functional test"),
                object("success", true, "semantic_verified", true), true);
        assertTrue(guard.checkCompletion("Плагин перезагружен. Проверил, что всё работает.").supported());
    }

    @Test
    void failedOrUnknownOutcomeDoesNotGroundSuccessClaim() {
        ReActProgressGuard guard = new ReActProgressGuard();
        guard.record("write_config", object("path", "config.yml"), object("success", false), false);
        guard.record("write_config", object("path", "another.yml"), object("success", true, "outcome_unknown", true), true);
        assertFalse(guard.checkCompletion("I updated the configuration file.").supported());
        assertFalse(guard.checkCompletion("Файл создан.").supported());
        guard.record("edit_file", object("path", "config.yml"), object("success", true, "path", "config.yml"), true);
        assertFalse(guard.checkCompletion("Файл изменён.").supported());
        assertTrue(guard.checkCompletion("Первый файл изменён, исход другого не подтверждён.").supported());
        assertFalse(guard.checkCompletion("Файл создан.").supported());
    }

    @Test
    void supportsParallelReadWorkersWithoutRacingState() throws Exception {
        var guard = new ReActProgressGuard();
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<ReActProgressGuard.Decision>> work = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                int index = i;
                work.add(() -> guard.record("read_config", object("path", "file" + index),
                        object("success", true, "content", "distinct" + index), true));
            }
            for (var result : pool.invokeAll(work)) assertFalse(result.get().stop());
        }
    }
    @Test void changingExpectedOutputDoesNotBypassUnknownCommandRetryGuard() {
        ReActProgressGuard g = new ReActProgressGuard();
        g.record("execute_command", object("command", "reactlab", "expected_output_line", "A"), object("success", false, "outcome_unknown", true), false);
        assertTrue(g.beforeCall("execute_command", object("command", "reactlab", "expected_output_line", "B")).block());
        assertTrue(g.beforeCall("execute_command", object("command", "reactlab")).block());
        assertFalse(g.beforeCall("execute_command", object("command", "other")).block());
    }

    @Test void actualNamedReloadAndMatchingTestOutputGroundHonestCompletion() {
        ReActProgressGuard g = new ReActProgressGuard();
        g.record("write_config", object("path", "reactlab.sk"), object("success", true, "created", true), true);
        g.record("execute_command", object("command", "sk reload reactlab"), object("success", true, "command", "sk reload reactlab",
                "reload_verified", true, "reload_receipt", "reported", "verification_status", "NAMED_SKRIPT_RELOAD_REPORTED"), true);
        assertTrue(g.checkCompletion("Script reloaded.").supported());
        assertFalse(g.checkCompletion("Verified it works.").supported());
        g.record("execute_command", object("command", "reactlab", "expected_output_line", "LAB-123"), object("success", true, "expected_output_observed", true, "observed_output_line", "LAB-123", "output_evidence_source", "fresh_server_thread_log"), true);
        assertTrue(g.checkCompletion("Script reloaded. Observed the reported marker LAB-123.").supported());
        assertFalse(g.checkCompletion("Script reloaded. Verified it works.").supported());
    }

    @Test void unrelatedProbeCannotGroundNamedWriteOrRead() {
        ReActProgressGuard g = new ReActProgressGuard();
        g.record("write_config", object("path", "plugins/items/probe.json"), object("success", true, "created", true), true);
        g.record("delete_file", object("path", "plugins/items/probe.json"), object("success", true), true);
        assertFalse(g.checkCompletion("Updated file crystal.yml.").supported());
        assertFalse(g.checkCompletion("I read the file crystal.yml.").supported());
        assertFalse(g.checkCompletion("I searched the config.").supported());
        assertTrue(g.checkCompletion("Read the config before editing.").supported());
        g.record("read_config", object("path", "plugins/items/crystal.yml"), object("success", true), true);
        assertTrue(g.checkCompletion("I read the file crystal.yml.").supported());
        assertFalse(g.checkCompletion("I read the file other.yml.").supported());
        g.record("edit_file", object("path", "plugins/items/crystal.yml"), object("success", true), true);
        assertTrue(g.checkCompletion("Updated file crystal.yml.").supported());
        assertFalse(g.checkCompletion("Updated file plugins/other/crystal.yml.").supported());
    }

    @Test void deniesSameExactPathAcrossReadToolsButNotAllowedChild() {
        ReActProgressGuard g = new ReActProgressGuard();
        g.record("list_directory", object("path", "plugins"), object("success", false, "error_code", "SecurityException"), false);
        assertTrue(g.beforeCall("search_files", object("path", "./plugins", "pattern", "foo")).block());
        assertTrue(g.beforeCall("inspect_archive", object("archive_path", "plugins")).block());
        assertFalse(g.beforeCall("read_config", object("path", "plugins/items/crystal.yml")).block());
        assertFalse(g.beforeCall("write_config", object("path", "plugins")).block());
    }

    @Test void actualBackupMentionsDoNotLookLikeSeparateArtifactCreation() {
        ReActProgressGuard g = new ReActProgressGuard();
        JsonObject r = object("success", true, "write_committed", true, "path", "plugins/items/crystal.yml", "backup_file", "20261229_183648_crystal.yml.bak");
        g.record("edit_file", object("path", "plugins/items/crystal.yml"), r, true);
        assertTrue(g.checkCompletion("Бэкапы созданы автоматически (два, до и после правок).").supported());
        assertTrue(g.checkCompletion("Изменён только этот файл (бэкап: `20261229_183648_…_crystal.yml.bak`).").supported());
        assertTrue(g.checkCompletion("Updated file crystal.yml. Backup: 20261229_183648_crystal.yml.bak.").supported());
        assertFalse(g.checkCompletion("Created file other.yml.").supported());
    }

    @Test void changingSearchArgumentsCannotEvadeDeniedScopeLoopStop() {
        ReActProgressGuard g = new ReActProgressGuard();
        g.record("read_config", object("path", "blocked"), object("success", false, "error_code", "SecurityException"), false);
        assertFalse(g.beforeCall("search_files", object("path", "blocked", "pattern", "one")).stop());
        assertFalse(g.beforeCall("grep_files", object("path", "blocked", "pattern", "two")).stop());
        assertTrue(g.beforeCall("list_directory", object("path", "blocked")).stop());
        assertFalse(g.beforeCall("read_config", object("path", "blocked/allowed.yml")).block());
    }

    @Test void actualLongRunLineDeletionAndBackupReportAreEditsNotFileOperations() {
        ReActProgressGuard g = new ReActProgressGuard();
        JsonObject r = object("success", true, "write_committed", true, "path", "plugins/items/crystal.yml", "backup_file", "20261229_184124_crystal.yml.bak", "reload_verified", true);
        g.record("edit_file", object("path", "plugins/items/crystal.yml"), r, true);
        assertTrue(g.checkCompletion("Бэкап создан инструментом: "+(char)96+"20261229_184124_233_…_crystal.yml.bak"+(char)96+".").supported());
        assertTrue(g.checkCompletion("Удалён только этот элемент lore. Версия файла изменилась.").supported());
        assertTrue(g.checkCompletion("I removed a line from the file crystal.yml.").supported());
        assertFalse(g.checkCompletion("I deleted the file crystal.yml.").supported());
        assertFalse(g.checkCompletion("I created a new file other.yml.").supported());
        assertFalse(g.checkCompletion("Файл удалён.").supported());
        ReActProgressGuard reader = new ReActProgressGuard();
        reader.record("read_config", object("path", "plugins/items/crystal.yml"), object("success", true), true);
        assertTrue(reader.checkCompletion("Прочитал файл crystal.yml. В прошлых шагах строка была удалена, файл сохранился. Отчёт плагина: "+(char)96+"Successfully reloaded !"+(char)96+".").supported());
        assertFalse(reader.checkCompletion("I deleted "+(char)96+"crystal.yml"+(char)96+".").supported());
    }

    @Test void bareNamedEiReloadClaimStillRequiresReceiptAfterStrippingQuotedLogs() {
        ReActProgressGuard g = new ReActProgressGuard();
        assertFalse(g.checkCompletion("Готово: в конец lore добавлена одна строка, EI перезагружен.").supported());
        assertFalse(g.checkCompletion("Готово: обычный КД возвращён к исходному значению, EI перезагружен.").supported());
        assertTrue(g.checkCompletion("Отчёт плагина в прошлом ходе: "+(char)96+"Successfully reloaded !"+(char)96+".").supported());
        g.record("execute_command", object("command", "ei reload"), object("success", true, "command", "ei reload",
                "reload_verified", true, "reload_receipt", "reported", "verification_status", "EXECUTABLEITEMS_RELOAD_REPORTED"), true);
        assertTrue(g.checkCompletion("EI перезагружен.").supported());
    }

    @Test void explicitFreshReadRequiresActualAttemptAndPassiveClaimRequiresSuccess() {
        ReActProgressGuard g = new ReActProgressGuard();
        String request = "Прочитай актуальный plugins/items/crystal.yml. Ничего не меняй.";
        assertFalse(g.checkRequestedRead(request).supported());
        assertFalse(g.checkCompletion("Прочитано полностью, без изменений.").supported());
        assertTrue(g.checkRequestedRead("Как прочитать plugins/items/crystal.yml?").supported());
        g.record("read_config", object("path", "plugins/items/probe.yml"), object("success", true), true);
        assertFalse(g.checkRequestedRead(request).supported());
        g.record("read_config", object("path", "plugins/items/crystal.yml"), object("success", false, "error", "not found"), false);
        assertTrue(g.checkRequestedRead(request).supported());
        ReActProgressGuard missing = new ReActProgressGuard();
        missing.record("read_config", object("path", "plugins/items/crystal.yml"), object("success", false), false);
        assertFalse(missing.checkCompletion("Прочитано полностью, без изменений.").supported());
        g.record("read_config", object("path", "plugins/items/crystal.yml"), object("success", true), true);
        assertTrue(g.checkCompletion("Прочитано полностью, без изменений.").supported());
    }
    @Test void coordinatedExplicitNegationDoesNotInventReloadClaims() {
        ReActProgressGuard g = new ReActProgressGuard();
        assertTrue(g.checkCompletion("Read-only investigation complete. Nothing on the server was edited or reloaded.").supported());
        assertTrue(g.checkCompletion("No file was read or written. No plugin was restarted.").supported());
        assertFalse(g.checkCompletion("Nothing on the server was edited, but the plugin was reloaded.").supported());
        assertFalse(g.checkCompletion("No file was written. Server restarted.").supported());
        assertFalse(g.checkCompletion("No file was edited, plugin reloaded.").supported());
    }
    @Test void changedArtifactRequiresExactFinalVersionCheckAndRepair() {
        var g = new ReActProgressGuard();
        String p = "plugins/ExecutableItems/items/test.yml", a = "sha256:" + "a".repeat(64), b = "sha256:" + "b".repeat(64);
        JsonObject path = object("path", p);
        g.record("write_config", path, object("success", true,"write_committed",true,"path",p,"version",a),true);
        assertFalse(g.checkArtifactValidation().supported());
        assertTrue(g.checkArtifactValidation().reason().contains(a));
        g.record("validate_artifact", path, object("success",true,"path",p,"version",a,"validation_status","FAIL"),true);
        assertFalse(g.checkArtifactValidation().supported());
        assertTrue(g.checkArtifactValidation().reason().contains("FAIL"));
        g.record("edit_file", path, object("success",true,"write_committed",true,"path",p,"version",b),true);
        g.record("validate_artifact", path, object("success",true,"path",p,"version",a,"validation_status","PASS"),true);
        assertFalse(g.checkArtifactValidation().supported());
        assertTrue(g.checkArtifactValidation().reason().contains("VERSION_CHANGED"));
        g.record("validate_artifact", path, object("success",true,"path",p,"version",b,"validation_status","PASS"),true);
        assertTrue(g.checkArtifactValidation().supported());
        assertFalse(g.checkCompletion("Verified it works.").supported());
        assertFalse(g.artifactValidationSummary().isBlank());
        // A later actual commit invalidates a prior validator receipt.
        g.record("edit_file",path,object("success",true,"write_committed",true,"path",p,"version",a),true);
        assertFalse(g.checkArtifactValidation().supported());
        g.record("delete_file",path,object("success",true,"deleted_path",p),true);
        assertTrue(g.checkArtifactValidation().supported());
        assertTrue(g.artifactValidationSummary().isBlank());
    }

    @Test void unavailableValidatorIsAnHonestScopeLimitNotGameplayProof() {
        var g = new ReActProgressGuard();
        String p = "plugins/Skript/scripts/test.sk", v = "sha256:" + "f".repeat(64);
        JsonObject path = object("path",p);
        g.record("write_config",path,object("success",true,"write_committed",true,"path",p,"version",v),true);
        g.record("validate_artifact",path,object("success",true,"path",p,"version",v,"validation_status","UNSUPPORTED"),true);
        assertTrue(g.checkArtifactValidation().supported());
        assertFalse(g.checkCompletion("Verified it works.").supported());
        String before = g.artifactValidationSummary();
        g.record("execute_command",object("command","sk reload other"),object("success",true,"reload_verified",true,"reload_receipt","reported","verification_status","NAMED_SKRIPT_RELOAD_REPORTED","command","sk reload other"),true);
        assertEquals(before,g.artifactValidationSummary());
        g.record("execute_command",object("command","sk reload test"),object("success",true,"reload_verified",true,"reload_receipt","reported","verification_status","NAMED_SKRIPT_RELOAD_REPORTED","command","sk reload test"),true);
        assertNotEquals(before,g.artifactValidationSummary());
        assertFalse(g.checkCompletion("Verified it works.").supported());
    }
    @Test void observedConcurrentRevisionInvalidatesPriorStaticPass() {
        var g=new ReActProgressGuard(); String p="plugins/test.yml",a="sha256:"+"a".repeat(64),b="sha256:"+"b".repeat(64);
        var path=object("path",p);
        g.record("write_config",path,object("success",true,"write_committed",true,"path",p,"version",a),true);
        g.record("validate_artifact",path,object("success",true,"path",p,"version",a,"validation_status","PASS"),true);
        assertTrue(g.checkArtifactValidation().supported());
        g.record("read_config",path,object("success",true,"path",p,"version",b),true);
        assertFalse(g.checkArtifactValidation().supported());
        g.record("validate_artifact",path,object("success",false,"path",p,"version",b,"error_code","VERSION_CONFLICT"),false);
        assertTrue(g.checkArtifactValidation().reason().contains("VERSION_CHANGED"));
    }

    @Test void typedReloadNeverTransfersAcrossPluginsOrNamedScripts() {
        var g=new ReActProgressGuard();
        g.record("execute_command",object("command","ei reload"),object("success",true,"command","ei reload",
                "reload_verified",true,"reload_receipt","reported","verification_status","EXECUTABLEITEMS_RELOAD_REPORTED"),true);
        assertTrue(g.checkCompletion("EI перезагружен.").supported());
        assertFalse(g.checkCompletion("Denizen перезагружен.").supported());
        assertFalse(g.checkCompletion("Перезагрузил Skript.").supported());
        assertFalse(g.checkCompletion("Skript reloaded.").supported());
        assertTrue(g.checkCompletion("EI перезагружен. Denizen не перезагружен.").supported());
        g.record("execute_command",object("command","sk reload report"),object("success",true,"command","sk reload report",
                "reload_verified",true,"reload_receipt","reported","verification_status","NAMED_SKRIPT_RELOAD_REPORTED"),true);
        assertTrue(g.checkCompletion("Skript reloaded report.sk.").supported());
        assertFalse(g.checkCompletion("Skript reloaded another.sk.").supported());
        var other=new ReActProgressGuard();
        other.record("execute_command",object("command","ei reload"),object("success",true,"command","denizen reload scripts",
                "reload_verified",true,"reload_receipt","reported","verification_status","DENIZEN_SCRIPTS_RELOAD_REPORTED"),true);
        assertFalse(other.checkCompletion("Denizen reloaded.").supported());
        other.record("execute_command",object("command","denizen reload scripts"),object("success",true,"command","denizen reload scripts",
                "reload_verified",true,"reload_receipt","reported","verification_status","DENIZEN_SCRIPTS_RELOAD_REPORTED"),true);
        assertTrue(other.checkCompletion("Denizen reloaded.").supported());
    }

    @Test void arbitraryOutputMarkerDoesNotCertifyGameplayOrPluginReload() {
        var g=new ReActProgressGuard();
        g.record("execute_command",object("command","say TEST","expected_output_line","TEST"),
                object("success",true,"command","say TEST","expected_output_observed",true,"observed_output_line","TEST",
                        "output_evidence_source","fresh_server_thread_log","verification_status","EXPECTED_OUTPUT_OBSERVED","verified",true),true);
        assertTrue(g.checkCompletion("Observed the requested marker TEST in the log.").supported());
        assertFalse(g.checkCompletion("Tested the item; it works.").supported());
        assertFalse(g.checkCompletion("Verified the item works.").supported());
        assertFalse(g.checkCompletion("EI reloaded.").supported());
    }

    @Test void onlyTypedNonexecutionAndSameEffectPermitSupersession() {
        String p="plugins/example.yml",v="sha256:"+"a".repeat(64);
        var g=new ReActProgressGuard();
        g.record("delete_file",object("path",p),object("success",false,"outcome","definitely_not_executed"),false);
        g.record("edit_file",object("path",p,"old_text","a","new_text","b"),
                object("success",true,"path",p,"write_committed",true,"version",v),true);
        assertTrue(g.hasUnresolvedMutations());
        g.record("delete_file",object("path",p),object("success",true,"deleted_path",p),true);
        assertFalse(g.hasUnresolvedMutations());

        var command=new ReActProgressGuard();
        command.record("execute_command",object("command","sk reload report"),
                object("success",false,"command_status","NOT_EXECUTED"),false);
        command.record("execute_command",object("command","skript reload report.sk"),
                object("success",true,"command_status","DISPATCHED_UNVERIFIED"),true);
        assertTrue(command.hasFailedMutations());
        command.record("execute_command",object("command","skript reload report.sk"),
                object("success",true,"command","skript reload report.sk","reload_verified",true,"reload_receipt","reported",
                        "verification_status","NAMED_SKRIPT_RELOAD_REPORTED"),true);
        assertFalse(command.hasUnresolvedMutations());

        var unknown=new ReActProgressGuard();
        unknown.record("write_config",object("path",p,"content","a"),object("success",false,"outcome_unknown",true),false);
        unknown.record("write_config",object("path",p,"content","b"),object("success",true,"path",p,"write_committed",true,"version",v),true);
        assertTrue(unknown.hasUnknownMutations());
        assertTrue(unknown.hasUnresolvedMutations());
    }

    @Test void explicitActionGuardDoesNotConfuseAdviceWithExecution() {
        var g=new ReActProgressGuard();
        assertFalse(g.checkRequestedAction("Implement /report").supported());
        assertFalse(g.checkRequestedAction("Создай файл plugins/Skript/scripts/report.sk").supported());
        for (String advice : List.of("Explain how to implement /report", "Придумай концепт /report",
                "Сделай пример /report в чате", "Create example report.sk", "How to create report.sk?",
                "Write report.sk in the message", "Создай идею предмета и объясни ее")) {
            assertTrue(g.checkRequestedAction(advice).supported(),advice);
        }
        String v="sha256:"+"a".repeat(64);
        g.record("read_config",object("path","plugins/Skript/scripts/unrelated.sk"),
                object("success",true,"path","plugins/Skript/scripts/unrelated.sk","version",v),true);
        assertFalse(g.checkRequestedAction("Implement /report").supported());
        // Language-agnostic: a committed Denizen/Java/alias configuration can implement
        // a command; this gate does not pretend to verify its semantics.
        g.record("write_config",object("path","plugins/Skript/scripts/report.sk","content","command /report:"),
                object("success",true,"path","plugins/Skript/scripts/report.sk","write_committed",true,"version",v),true);
        assertTrue(g.checkRequestedAction("Implement /report").supported());
        assertTrue(g.checkRequestedAction("Создай файл plugins/Skript/scripts/report.sk").supported());
        assertFalse(g.checkRequestedAction("Create file plugins/Denizen/scripts/report.dsc").supported());
        var denizen=new ReActProgressGuard();
        denizen.record("write_config",object("path","plugins/Denizen/scripts/report.dsc","content","report_cmd:"),
                object("success",true,"path","plugins/Denizen/scripts/report.dsc","write_committed",true,"version",v),true);
        assertTrue(denizen.checkRequestedAction("Implement /report").supported());
    }
}