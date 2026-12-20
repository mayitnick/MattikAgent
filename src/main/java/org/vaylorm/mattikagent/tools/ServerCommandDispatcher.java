package org.vaylorm.mattikagent.tools;

/**
 * Интерфейс диспетчера команд сервера для синхронного выполнения в Paper или через RCON.
 */
@FunctionalInterface
public interface ServerCommandDispatcher {
    String dispatch(String command) throws Exception;
}
