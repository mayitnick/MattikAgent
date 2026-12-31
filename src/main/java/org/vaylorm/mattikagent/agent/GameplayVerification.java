package org.vaylorm.mattikagent.agent;

import java.util.List;

/** Replay the same ordered evidence semantics used by the live artifact ledger.
 * Readiness only permits offering a gameplay test; it is not functional proof. */
final class GameplayVerification {
    record Assessment(boolean changed, boolean ready, List<String> paths,
                      boolean canAcceptAdminConfirmation, String recoveryHint, boolean deletionOnly) {
        Assessment(boolean changed, boolean ready, List<String> paths) {
            this(changed,ready,paths,ready,"",false);
        }
        Assessment(boolean changed, boolean ready, List<String> paths, boolean canAcceptAdminConfirmation, String recoveryHint) {
            this(changed,ready,paths,canAcceptAdminConfirmation,recoveryHint,false);
        }
    }
    static Assessment assess(List<TaskCheckpointStore.Evidence> evidence) {
        var ledger=new ArtifactVerificationLedger();
        for(var entry:evidence) ledger.record(entry.tool(),entry.arguments(),entry.result(),entry.success());
        return ledger.gameplayAssessment();
    }
}
