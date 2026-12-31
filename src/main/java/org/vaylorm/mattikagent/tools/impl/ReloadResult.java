package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;

/** Records the optional reload separately from a committed file mutation. */
final class ReloadResult {
    private ReloadResult() {}
    static void record(JsonObject args, JsonObject result, ServerCommandDispatcher dispatcher) {
        if (!args.has("reload_command") || args.get("reload_command").isJsonNull()) return;
        if (!args.get("reload_command").isJsonPrimitive() || !args.getAsJsonPrimitive("reload_command").isString()) {
            result.addProperty("reload_executed", false);
            result.addProperty("reload_verified", false);
            result.addProperty("reload_status", "NOT_EXECUTED");
            result.addProperty("reload_error", "Invalid reload_command: expected a string.");
            return;
        }
        String command = args.get("reload_command").getAsString().trim();
        if (command.startsWith("/")) command = command.substring(1).trim();
        result.addProperty("reload_command", command);
        result.addProperty("reload_verified", false);
        if (command.isEmpty() || dispatcher == null) {
            result.addProperty("reload_executed", false);
            result.addProperty("reload_status", "NOT_EXECUTED");
            result.addProperty("reload_error", "Reload command was empty or no command dispatcher is available.");
            return;
        }
        try {
            var receipt = dispatcher.dispatchWithEvidence(command);
            String output = receipt.output() == null ? "" : receipt.output();
            String tail = receipt.appendedLogTail() == null ? "" : receipt.appendedLogTail();
            var verification = ExecuteCommandTool.asResult(command, new ExecuteCommandTool.DispatchOutcome(true, output, tail));
            boolean verified = verification.has("reload_verified") && verification.get("reload_verified").getAsBoolean();
            result.addProperty("reload_executed", true); // dispatch returned, not necessarily a successful reload
            result.addProperty("reload_verified", verified);
            result.addProperty("reload_status", verified ? verification.get("verification_status").getAsString() : "DISPATCHED_UNVERIFIED");
            result.addProperty("reload_output", output);
            if (!tail.isEmpty()) result.addProperty("reload_unattributed_log_tail", tail);
            if (verified) {
                result.add("reload_receipt", verification.get("reload_receipt"));
                result.addProperty("reload_message", "File committed; plugin reported reload. Gameplay remains unverified.");
            } else {
                result.addProperty("reload_message", "File committed; verify the reload via server logs or the actual plugin state.");
            }
        } catch (ExecuteCommandTool.DispatchFailure failure) {
            result.addProperty("reload_executed", false);
            result.addProperty("reload_status", failure.status().name());
            result.addProperty("reload_error", failure.getMessage());
            if(failure.errorCode()!=null)result.addProperty("reload_error_code",failure.errorCode());
            if (failure.status() == ExecuteCommandTool.DispatchStatus.UNKNOWN) {
                result.addProperty("reload_outcome_unknown", true);
                result.addProperty("outcome_unknown", true);
                result.addProperty("retryable", false);
            }
        } catch (Exception failure) {
            result.addProperty("reload_executed", false);
            result.addProperty("reload_status", "UNKNOWN");
            result.addProperty("reload_outcome_unknown", true);
            result.addProperty("outcome_unknown", true);
            result.addProperty("retryable", false);
            result.addProperty("reload_error", "File committed, but reload outcome is unknown: " + failure.getClass().getSimpleName());
        }
    }
}
