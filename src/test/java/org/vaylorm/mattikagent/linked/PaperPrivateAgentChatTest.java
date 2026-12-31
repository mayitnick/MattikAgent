package org.vaylorm.mattikagent.linked;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class PaperPrivateAgentChatTest {
    @Test void actualPaperEventLeavesNormalChatAloneAndDispatchesOptInOnlyAfterMainThreadAclCheck() {
        var allowed = new AtomicBoolean(true);
        var enabled = new AtomicBoolean(false);
        var relaySafe = new AtomicBoolean(false);
        var id = UUID.randomUUID();
        List<Runnable> mainQueue = new ArrayList<>();
        List<String> submitted = new ArrayList<>();
        Player player = proxy(Player.class,(p,m,a) -> switch (m.getName()) {
            case "getUniqueId" -> id;
            case "isOnline" -> true;
            case "hasPermission" -> allowed.get();
            case "sendMessage" -> null;
            default -> throw new AssertionError(m.getName());
        });
        BukkitScheduler scheduler = proxy(BukkitScheduler.class,(p,m,a) -> {
            assertEquals("runTask",m.getName());
            mainQueue.add((Runnable)a[1]);
            return null;
        });
        PluginManager pm = proxy(PluginManager.class,(p,m,a)-> {
            assertEquals("registerEvents",m.getName()); return null;
        });
        Server server = proxy(Server.class,(p,m,a) -> switch (m.getName()) {
            case "getPlayer" -> player;
            case "getScheduler" -> scheduler;
            case "getPluginManager" -> pm;
            default -> throw new AssertionError(m.getName());
        });
        Plugin plugin = proxy(Plugin.class,(p,m,a) -> {
            assertEquals("getServer",m.getName()); return server;
        });
        try (var chat = new PaperPrivateAgentChat(plugin,enabled::get,(p,text)->submitted.add(text),relaySafe::get)) {
            assertFalse(chat.toggle(player));
            var normal = event(player,"ordinary");
            chat.onChat(normal);
            assertFalse(normal.isCancelled()); assertEquals(1,normal.viewers().size()); assertTrue(mainQueue.isEmpty());

            enabled.set(true);
            assertFalse(chat.toggle(player));
            relaySafe.set(true);
            assertTrue(chat.toggle(player));
            var privateEvent = event(player,"private ask");
            chat.onChat(privateEvent);
            assertTrue(privateEvent.isCancelled()); assertTrue(privateEvent.viewers().isEmpty());
            assertEquals(Component.empty(),privateEvent.message());
            assertTrue(submitted.isEmpty(),"must wait for main thread");
            mainQueue.removeFirst().run();
            assertEquals(List.of("private ask"),submitted);

            var moderated = event(player,"already cancelled");
            moderated.setCancelled(true);
            chat.onChat(moderated);
            assertTrue(mainQueue.isEmpty(),"do not bypass earlier moderation");

            var queued = event(player,"not public after revocation");
            chat.onChat(queued);
            allowed.set(false);
            mainQueue.removeFirst().run();
            assertTrue(queued.isCancelled()); assertEquals(1,submitted.size());
            var ordinaryAfter = event(player,"ordinary again");
            chat.onChat(ordinaryAfter);
            assertFalse(ordinaryAfter.isCancelled());

            allowed.set(true); assertTrue(chat.toggle(player));
            relaySafe.set(false);
            var unsafe = event(player,"never relay");
            chat.onChat(unsafe);
            assertTrue(unsafe.isCancelled()); assertEquals(Component.empty(),unsafe.message());
            mainQueue.removeFirst().run();
            assertEquals(1,submitted.size());
            relaySafe.set(true);
            var duplicate = event(player,"duplicate modern event");
            chat.onChat(duplicate); assertTrue(duplicate.isCancelled());
            assertTrue(mainQueue.isEmpty());
            assertFalse(chat.toggle(player)); // explicitly return to ordinary chat
            assertTrue(chat.toggle(player));
            chat.clear();
            var afterReset = event(player,"normal after reset");
            chat.onChat(afterReset);
            assertFalse(afterReset.isCancelled()); assertTrue(mainQueue.isEmpty());
        }
    }

    private static AsyncChatEvent event(Player player,String text) {
        Component message=Component.text(text);
        Set<Audience> viewers=new HashSet<>(List.of(Audience.empty()));
        return new AsyncChatEvent(true,player,viewers, (p,n,m,v)->m, message,message,SignedMessage.system(text,message));
    }
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler h) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},h));
    }
}
