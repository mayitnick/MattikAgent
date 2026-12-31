package org.vaylorm.mattikagent.agent;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.CompletionException;
import static org.junit.jupiter.api.Assertions.*;

class TaskPresentationTest {
    @Test void distinguishesDispatchFromTypedEvidence() {
        var c=TaskPresentation.counts(List.of(
            new ActionStep("execute_command","secret",true,"raw","Команда отправлена; эффект не проверен"),
            new ActionStep("read_config","example.yml",true,"raw","Прочитано строк: 12/20"),
            new ActionStep("edit_file","example.yml",true,"raw","Файл записан"),
            new ActionStep("validate_artifact","example.yml",true,"raw","Статическая проверка: OK"),
            new ActionStep("validate_artifact","bad.yml",true,"raw","Найдены ошибки артефакта"),
            new ActionStep("validate_artifact","script.sk",true,"raw","Валидатор недоступен")));
        assertEquals(6,c.total());
        assertEquals(1,c.verified());
        assertEquals(1,c.written());
        assertEquals(1,c.received());
        assertEquals(2,c.unverified());
        assertEquals(1,c.failed());
    }

    @Test void reloadReportedErrorIsNotHiddenByTransportSuccessOrMarker() {
        var result=new com.google.gson.JsonObject();
        result.addProperty("success",true);
        result.addProperty("command_status","DISPATCHED_UNVERIFIED");
        result.addProperty("reload_observation_status","SENDER_REPORTED_ERROR");
        result.addProperty("expected_output_observed",true);
        String fact=ActionStep.observationFrom("execute_command",result,true);
        assertEquals(TaskPresentation.Receipt.FAILED,TaskPresentation.receipt(
                new ActionStep("execute_command","sk reload report.sk",true,"",fact)));
        result.addProperty("reload_observation_status","OBSERVATION_INCOMPLETE");
        fact=ActionStep.observationFrom("execute_command",result,true);
        assertEquals(TaskPresentation.Receipt.UNVERIFIED,TaskPresentation.receipt(
                new ActionStep("execute_command","sk reload report.sk",true,"",fact)));
    }

    @Test void errorTextNeverLeaksRawMessageOrNull() {
        var error=new CompletionException(new RuntimeException("api_key=SECRET"));
        String text=TaskPresentation.errorText(error,"PROVIDER_UNAVAILABLE","test-id");
        assertTrue(text.contains("временно недоступен"));
        assertTrue(text.contains("test-id"));
        assertFalse(text.contains("SECRET"));
        assertFalse(TaskPresentation.errorText(new RuntimeException(),null,"id").contains("null"));
    }

    @Test void providerPauseOffersCorrectNextStepWithoutJargon() {
        String quota=TaskPresentation.providerPauseMessage("HTTP_429:QUOTA_EXHAUSTED");
        assertTrue(quota.contains("баланс"));
        assertTrue(quota.contains("владельца"));
        String auth=TaskPresentation.providerPauseMessage("HTTP_401:ACCESS_DENIED");
        assertTrue(auth.contains("ключ"));
        assertFalse(auth.contains("баланс"));
        assertTrue(TaskPresentation.providerPauseMessage("HTTP_429:RATE_LIMIT").contains("позже"));
        assertFalse(quota.contains("шлюз"));
    }

    @Test void pausedReasonsDistinguishOwnerLimitsAndNoProgress() {
        assertTrue(TaskPresentation.pauseReason("soft_stop").contains("администратором"));
        assertTrue(TaskPresentation.pauseReason("budget_tokens").contains("токенов"));
        assertTrue(TaskPresentation.pauseReason("loop_no_progress").contains("без новых результатов"));
    }
}
