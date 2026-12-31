package org.vaylorm.mattikagent.linked;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.BiFunction;

/** Optional private Paper presentation. Caller creates only when explicitly enabled.
 * No Discord API calls on Paper main; no broadcasting, no new Discord ingress.
 * The original task flow remains responsible for result delivery to Discord. */
public final class PaperLinkedAdminBridge implements AutoCloseable {
    private static final String ADMIN = "mattikagent.admin";
    private final Plugin plugin;
    private final LinkedTaskContinuity continuity;
    private final BooleanSupplier enabled;
    private final Predicate<UUID> localHudBusy;
    private final AtomicBoolean closed = new AtomicBoolean(), pollInFlight = new AtomicBoolean();
    private final ExecutorService lookups = new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "Mattik-Linked-Admin"); thread.setDaemon(true); return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final BukkitTask ticker;

    public PaperLinkedAdminBridge(Plugin plugin, LinkedTaskContinuity continuity, BooleanSupplier enabled,
                                  Predicate<UUID> localHudBusy) {
        this.plugin = plugin;
        this.continuity = continuity;
        this.enabled = enabled;
        this.localHudBusy = localHudBusy;
        ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 20L, 40L);
    }

    private boolean available() {
        return !closed.get() && plugin.isEnabled() && enabled.getAsBoolean();
    }

    private void tick() {
        if (!available() || !continuity.hasActive() || !pollInFlight.compareAndSet(false,true)) return;
        // Only UUIDs of currently online permitted Minecraft admins leave main.
        List<UUID> eligible = new ArrayList<>();
        for (Player p : plugin.getServer().getOnlinePlayers())
            if (p.hasPermission(ADMIN) && !localHudBusy.test(p.getUniqueId())) eligible.add(p.getUniqueId());
        try {
            lookups.execute(() -> {
                try {
                    for (UUID id : eligible) {
                        if (closed.get()) return;
                        var progress = continuity.progressFor(id, true);
                        if (!progress.isEmpty()) onMain(() -> actionbar(id, progress));
                    }
                } finally { pollInFlight.set(false); }
            });
        } catch (RejectedExecutionException full) { pollInFlight.set(false); }
    }

    private void actionbar(UUID id, List<LinkedTaskContinuity.Progress> progress) {
        if (!available() || localHudBusy.test(id)) return;
        Player recipient = plugin.getServer().getPlayer(id);
        if (recipient == null || !recipient.isOnline() || !recipient.hasPermission(ADMIN)) return;
        var first = progress.getFirst();
        if (!continuity.stillActive(first.route())) return; // avoid stale actionbar after this task ends
        String text = "MattikAgent · Операций: " + first.completedOperations() + " | "
                + elapsed(first.elapsedSeconds()) + " | " + first.currentSliceTokens() + " токенов"
                + (progress.size() > 1 ? " | +" + (progress.size()-1) + " задач" : "");
        recipient.sendActionBar(Component.text(text, NamedTextColor.GOLD));
    }

    /** Called with an authenticated original Discord terminal result after the
     * independent Discord delivery has been enqueued. If offline/denied, do not
     * queue a delayed copy: original Discord is the authoritative report. */
    public void mirrorTerminal(LinkedTaskContinuity.Terminal terminal) {
        if (terminal == null || closed.get()) return;
        try {
            lookups.execute(() -> continuity.recipient(terminal).ifPresent(id ->
                    onMain(() -> {
                        if (!available()) return;
                        Player player = plugin.getServer().getPlayer(id);
                        if (player == null || !player.isOnline() || !player.hasPermission(ADMIN)) return;
                        player.sendMessage(Component.text("MattikAgent · Discord: " + terminal.stateLabel(), NamedTextColor.GOLD));
                        String body = terminal.privatePreview();
                        if (!body.isBlank()) player.sendMessage(Component.text(body, NamedTextColor.GRAY));
                    })));
        } catch (RejectedExecutionException full) { /* original Discord report remains available */ }
    }

    /** Resolve explicit parked task linkage off-thread. Main thread checks the
     * same live player and permission again before nonblocking queue admission. */
    public void requestResume(Player player, String selectedId, String feedback,
                              BiFunction<LinkedTaskContinuity.Route,String,String> enqueue) {
        if (!available() || !player.hasPermission(ADMIN)) return;
        UUID owner = player.getUniqueId();
        try {
            lookups.execute(() -> {
                var route = continuity.parkedFor(owner,true,selectedId);
                onMain(() -> {
                    Player current = plugin.getServer().getPlayer(owner);
                    if (!available() || current == null || current != player || !current.hasPermission(ADMIN)) return;
                    if (route.isEmpty()) {
                        current.sendMessage(Component.text("Связанная задача недоступна. Продолжи её в исходном Discord-канале."));
                        return;
                    }
                    String answer;
                    try { answer = enqueue.apply(route.get(),feedback); }
                    catch (RuntimeException unavailable) { answer = "Продолжение не поставлено в очередь."; }
                    current.sendMessage(Component.text(answer));
                });
            });
        } catch (RejectedExecutionException full) {
            player.sendMessage(Component.text("Проверка привязки занята. Попробуй ещё раз."));
        }
    }

    private void onMain(Runnable task) {
        if (closed.get()) return;
        try { plugin.getServer().getScheduler().runTask(plugin, task); }
        catch (RuntimeException disabled) { /* no delayed delivery after shutdown */ }
    }

    private static String elapsed(long seconds) { return seconds < 60 ? seconds + " с" : seconds/60 + " мин " + seconds%60 + " с"; }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ticker.cancel();
        lookups.shutdownNow();
        continuity.clear();
    }
}
