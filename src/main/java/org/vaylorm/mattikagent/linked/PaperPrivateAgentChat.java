package org.vaylorm.mattikagent.linked;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.Plugin;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Explicit /agent chat opt-in. The callback must be the same permission-checked
 * normal /agent ask entry point, executed on Paper main. Other server plugins
 * that deliberately inspect cancelled chat may still see the event; this is
 * not end-to-end confidentiality. No originating raw line is logged or sent
 * to public chat by this adapter. */
public final class PaperPrivateAgentChat implements Listener, AutoCloseable {
    private static final String ADMIN = "mattikagent.admin";
    private final Plugin plugin;
    private final BooleanSupplier enabled;
    private final BooleanSupplier relaySafe;
    private final BiConsumer<Player, String> submit;
    private final PrivateAgentChatMode mode = new PrivateAgentChatMode();
    private final java.util.Set<UUID> relayBlocked = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public PaperPrivateAgentChat(Plugin plugin, BooleanSupplier enabled, BiConsumer<Player,String> submit) {
        this(plugin, enabled, submit, () -> true);
    }

    public PaperPrivateAgentChat(Plugin plugin, BooleanSupplier enabled, BiConsumer<Player,String> submit,
                                 BooleanSupplier relaySafe) {
        this.plugin = Objects.requireNonNull(plugin);
        this.relaySafe = Objects.requireNonNull(relaySafe);
        this.enabled = Objects.requireNonNull(enabled);
        this.submit = Objects.requireNonNull(submit);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Main-thread command handler; normal permissions never derive from a Discord link. */
    public boolean toggle(Player player) {
        UUID id = player.getUniqueId();
        if (mode.active(id)) {
            mode.disable(id);
            relayBlocked.remove(id);
            player.sendMessage(Component.text("Личный чат MattikAgent выключен. Обычный чат снова активен."));
            return false;
        }
        if (!relaySafe.getAsBoolean()) {
            player.sendMessage(Component.text("Private agent chat unavailable: DiscordSRV chat relay settings are unsafe. Use /agent ask instead."));
            return false;
        }
        if (!enabled.getAsBoolean() || !player.hasPermission(ADMIN) || !mode.enable(id,true)) {
            player.sendMessage(Component.text("Личный чат MattikAgent недоступен."));
            return false;
        }
        player.sendMessage(Component.text("Личный чат MattikAgent включён. Сообщения отправляются агенту, а не в обычный чат. "
                + "Другие плагины могут читать отменённые события; при необходимости используй /agent ask. "
                + "Выключить: /agent chat. После выхода режим сбросится."));
        return true;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onChat(AsyncChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        long generation = mode.generation(id);
        if (generation == 0) return; // no change whatever to an ordinary chat message
        boolean alreadyCancelled = event.isCancelled();
        String raw = PlainTextComponentSerializer.plainText().serialize(event.message());
        event.setCancelled(true);
        event.viewers().clear();
        event.message(Component.empty());
        if (relayBlocked.contains(id) || !relaySafe.getAsBoolean()) {
            disableUnsafe(id);
            return;
        }
        // Respect moderation cancellation; never make a cancelled chat into an agent request.
        if (alreadyCancelled) return;
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Player player = plugin.getServer().getPlayer(id);
                if (player == null || !player.isOnline()) { mode.disable(id); return; }
                if (relayBlocked.contains(id) || !relaySafe.getAsBoolean()) {
                    disableUnsafe(id);
                    return;
                }
                boolean admin = enabled.getAsBoolean() && player.hasPermission(ADMIN);
                if (!mode.authorize(id, generation, admin)) {
                    player.sendMessage(Component.text("Сообщение не отправлено: режим изменился или доступ отозван."));
                    return;
                }
                String text = raw.strip();
                if (text.isEmpty() || text.length() > 2000) {
                    player.sendMessage(Component.text("Сообщение агенту должно содержать от 1 до 2000 символов."));
                    return;
                }
                try { submit.accept(player,text); }
                catch (RuntimeException unavailable) {
                    player.sendMessage(Component.text("Не удалось отправить запрос агенту."));
                }
            });
        } catch (RuntimeException pluginDisabled) { mode.disable(id); /* never broadcast on failure */ }
    }

    /** A relay switched to legacy mode during a session must not receive the next private line. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    @SuppressWarnings("deprecation")
    public void onLegacyChat(AsyncPlayerChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (!mode.active(id) || (!relayBlocked.contains(id) && relaySafe.getAsBoolean())) return;
        event.setCancelled(true);
        event.setMessage("");
        try { event.getRecipients().clear(); } catch (UnsupportedOperationException ignored) {}
        disableUnsafe(id);
    }

    private void disableUnsafe(UUID id) {
        // Keep intercepting until explicit toggle: the same underlying message may
        // still be delivered in the other (legacy/modern) form after this handler.
        if (!relayBlocked.add(id)) return;
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Player player = plugin.getServer().getPlayer(id);
                if (player != null && player.isOnline()) {
                    player.sendMessage(Component.text("Private agent chat paused: DiscordSRV relay settings changed. Messages are discarded. Toggle /agent chat off or use /agent ask."));
                }
            });
        } catch (RuntimeException disabled) { /* do not broadcast */ }
    }

    @EventHandler public void onQuit(PlayerQuitEvent event) { mode.disable(event.getPlayer().getUniqueId()); relayBlocked.remove(event.getPlayer().getUniqueId()); }

    /** Invoke on reload/disable; never persist opt-in between logins. */
    public void clear() { mode.clear(); relayBlocked.clear(); }
    @Override public void close() { clear(); HandlerList.unregisterAll(this); }
}
