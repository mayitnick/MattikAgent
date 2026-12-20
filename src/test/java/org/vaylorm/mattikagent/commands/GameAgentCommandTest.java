package org.vaylorm.mattikagent.commands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.agent.AgentEngine;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GameAgentCommandTest {
    @TempDir Path temp;

    @Test
    void askAndReportKeepThePermissionGate() {
        var messages = new ArrayList<Component>();
        var command = new AgentCommand(null, null);
        var sender = sender(false, messages);
        assertTrue(command.onCommand(sender, command(), "agent", new String[]{"ask", "test"}));
        assertTrue(command.onCommand(sender, command(), "agent", new String[]{"last"}));
        assertEquals(2, messages.size());
        for (Component message : messages) {
            assertTrue(((TextComponent) message).content().contains("нет прав"));
        }
    }

    @Test
    void authorizedAskReportsAnUnavailableEngine() {
        var messages = new ArrayList<Component>();
        assertTrue(new AgentCommand(null, null).onCommand(sender(true, messages), command(),
                "agent", new String[]{"ask", "test"}));
        assertEquals(1, messages.size());
        assertTrue(((TextComponent) messages.getFirst()).content().contains("не инициализирован"));
    }

    @Test
    void immediatePlayerCancelCannotLeakIntoNextRequestWithSameSession() throws Exception {
        var agent = new AgentEngine(null, null, null, Logger.getAnonymousLogger(), temp.toFile(), null);
        var cancelled = new AgentEngine.PlayerTaskControl();
        var next = new AgentEngine.PlayerTaskControl();
        cancelled.cancel();
        var firstResult = agent.processPlayerQuery("player_test", "test", "test", null, cancelled).get(5, TimeUnit.SECONDS);
        assertEquals(0, firstResult.steps().size());
        assertEquals(AgentEngine.PlayerTaskState.STOPPED, cancelled.state());
        var nextResult = agent.processPlayerQuery("player_test", "clear", "test", null, next).get(5, TimeUnit.SECONDS);
        assertTrue(nextResult.content().contains("очищена"));
        assertEquals(AgentEngine.PlayerTaskState.DONE, next.state());
    }

    private static Command command() {
        return new Command("agent") {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                throw new AssertionError("Tests call the registered command executor directly");
            }
        };
    }

    private static CommandSender sender(boolean allowed, List<Component> messages) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "hasPermission" -> allowed;
                        case "sendMessage" -> {
                            messages.add((Component) args[0]);
                            yield null;
                        }
                        default -> throw new AssertionError("Unexpected call: " + method.getName());
                    };
                });
    }
}
