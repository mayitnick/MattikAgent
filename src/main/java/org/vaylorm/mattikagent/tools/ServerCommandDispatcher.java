package org.vaylorm.mattikagent.tools;

/**
 * Интерфейс диспетчера команд сервера для синхронного выполнения в Paper или через RCON.
 */
@FunctionalInterface
public interface ServerCommandDispatcher {
    String dispatch(String command) throws Exception;

    /** Keep fresh log context with a successful dispatch. Legacy RCON/test callers
     * remain a functional interface and provide only directly captured output. */
    record Receipt(String output, String appendedLogTail) {}
    default Receipt dispatchWithEvidence(String command) throws Exception {
        return new Receipt(dispatch(command), "");
    }
}
