package org.vaylorm.mattikagent.commands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.agent.QueryResult;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/** Paper-only task presentation. All map and Player access stays on the server thread. */
final class GameAgentTasks {
    private static final String PERMISSION = "mattikagent.admin";
    private static final int MAX_REPORTS = 100;
    private final MattikAgentPlugin plugin;
    private final AgentEngine engine;
    private final Map<UUID, Task> active = new LinkedHashMap<>();
    private final Map<UUID, Report> reports = new LinkedHashMap<>();
    private BukkitTask heartbeat;
    private long nextId;

    GameAgentTasks(MattikAgentPlugin plugin, AgentEngine engine) {
        this.plugin = plugin;
        this.engine = engine;
    }

    boolean busy(Player player) {
        return active.containsKey(player.getUniqueId());
    }

    void forgetReport(Player player) {
        reports.remove(player.getUniqueId());
    }

    void start(Player player, String query) {
        UUID owner = player.getUniqueId();
        if (busy(player)) {
            player.sendMessage(Component.text("У тебя уже есть активная задача. ", NamedTextColor.YELLOW)
                    .append(controls(active.get(owner))));
            return;
        }
        Task task = new Task(++nextId);
        active.put(owner, task);
        try {
            task.future = engine.processPlayerQuery("player_" + owner, query, player.getName() + " (игра)",
                    (status, steps) -> task.steps.set(steps.size()), task.control);
        } catch (RuntimeException error) {
            task.future = CompletableFuture.failedFuture(error);
        }
        player.sendMessage(Component.text("🦊 Задача #" + task.id + " принята. ", NamedTextColor.GOLD)
                .append(controls(task)));
        player.sendActionBar(statusLine(task));
        if (heartbeat == null) heartbeat = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 10L, 20L);
    }

    void showStatus(Player player, String expectedId) {
        Task task = active.get(player.getUniqueId());
        if (!matches(task, expectedId)) {
            player.sendMessage(Component.text("Эта задача больше не выполняется. ", NamedTextColor.GRAY)
                    .append(button("[Последний отчёт]", "/agent last", "Открыть последний отчёт")));
            return;
        }
        player.sendMessage(statusLine(task).append(Component.space()).append(controls(task)));
    }

    void stop(Player player, String expectedId, boolean soft) {
        Task task = active.get(player.getUniqueId());
        if (!matches(task, expectedId) || task.future.isDone()) {
            player.sendMessage(Component.text("Нет подходящей активной задачи для остановки.", NamedTextColor.GRAY));
            return;
        }
        if (soft) task.control.requestSummary();
        else task.control.cancel();
        player.sendMessage(Component.text(soft ? "Запрошено завершение с отчётом."
                : "Запрошена остановка. Уже выполненные действия не откатываются.", NamedTextColor.YELLOW));
    }

    void showReport(Player player, String expectedId, int page) {
        Report report = reports.get(player.getUniqueId());
        if (report == null || (expectedId != null && !Long.toString(report.id()).equals(expectedId))) {
            player.sendMessage(Component.text("Этот отчёт недоступен. Используй /agent last для последнего.",
                    NamedTextColor.GRAY));
            return;
        }
        int pages = Math.ceilDiv(report.lines().size(), GameTaskText.PAGE_LINES);
        if (page < 1 || page > pages) {
            player.sendMessage(Component.text("Страницы отчёта: 1–" + pages + ".", NamedTextColor.GRAY));
            return;
        }
        player.sendMessage(Component.text("── Отчёт #" + report.id() + " · " + page + "/" + pages + " ──",
                NamedTextColor.GOLD));
        int start = (page - 1) * GameTaskText.PAGE_LINES;
        for (int i = start; i < Math.min(start + GameTaskText.PAGE_LINES, report.lines().size()); i++) {
            player.sendMessage(Component.text(report.lines().get(i), NamedTextColor.WHITE));
        }
        Component controls = Component.empty();
        if (page > 1) controls = controls.append(reportButton("[Назад]", report.id(), page - 1));
        if (page < pages) controls = controls.append(Component.space()).append(reportButton("[Далее]", report.id(), page + 1));
        if (pages > 1) player.sendMessage(controls);
    }

    private void tick() {
        Iterator<Map.Entry<UUID, Task>> iterator = active.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Task task = entry.getValue();
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player != null && !player.hasPermission(PERMISSION)) player = null;
            if (task.future.isDone()) {
                iterator.remove();
                finish(entry.getKey(), task, player);
            } else if (player != null) {
                player.sendActionBar(statusLine(task));
            }
        }
        if (active.isEmpty()) {
            heartbeat.cancel();
            heartbeat = null;
        }
    }

    private void finish(UUID owner, Task task, Player player) {
        QueryResult result = null;
        try {
            result = task.future.join(); // Only called after isDone; never blocks the server thread.
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "In-game MattikAgent task #" + task.id + " failed", error);
        }
        var state = result == null ? AgentEngine.PlayerTaskState.ERROR : task.control.state();
        int steps = result == null || result.steps() == null ? task.steps.get() : result.steps().size();
        String body = result == null ? "" : result.content();
        if (state == AgentEngine.PlayerTaskState.ERROR) {
            // The raw error may contain provider/connection details. See the server log.
            body = "Агент не завершил задачу. Подробности ошибки смотри в журнале сервера.";
        } else if (state == AgentEngine.PlayerTaskState.STOPPED) {
            body = "Задача остановлена. Уже выполненные действия не откатываются.";
        }
        String report = state.label() + " · шагов: " + steps + " · " + elapsed(task) + "\n\n" + body;
        if (result != null && result.hasSteps()) {
            StringBuilder details = new StringBuilder("\n\nВыполненные действия:");
            result.steps().stream().limit(120).forEach(step -> details.append("\n")
                    .append(step.success() ? "✓ " : "× ").append(GameTaskText.preview(step.toolName())));
            if (steps > 120) details.append("\nОстальных шагов: ").append(steps - 120);
            report += details;
        }
        reports.remove(owner);
        reports.put(owner, new Report(task.id, GameTaskText.reportLines(report)));
        if (reports.size() > MAX_REPORTS) reports.remove(reports.keySet().iterator().next());
        if (player != null) {
            player.sendActionBar(Component.empty());
            player.sendMessage(Component.text("🦊 #" + task.id + " " + state.label() + " · шагов: " + steps + " · "
                    + elapsed(task) + " ", NamedTextColor.GOLD)
                    .append(reportButton("[Отчёт]", task.id, 1)));
            String summary = GameTaskText.preview(body);
            if (!summary.isBlank()) player.sendMessage(Component.text(summary, NamedTextColor.GRAY));
        }
    }

    private static boolean matches(Task task, String expectedId) {
        return task != null && (expectedId == null || Long.toString(task.id).equals(expectedId));
    }

    private static Component statusLine(Task task) {
        String stage = task.control.isStopping() ? "Останавливаю" : task.control.phase();
        return Component.text("🦊 #" + task.id + " · " + stage + " · шагов: " + task.steps.get()
                + " · " + elapsed(task), NamedTextColor.GOLD);
    }

    private static String elapsed(Task task) {
        long seconds = Math.max(0, (System.nanoTime() - task.started) / 1_000_000_000L);
        return seconds >= 60 ? (seconds / 60) + " мин " + (seconds % 60) + " с" : seconds + " с";
    }

    private static Component controls(Task task) {
        return button("[Статус]", "/agent task " + task.id, "Посмотреть ход задачи")
                .append(Component.space())
                .append(button("[Остановить]", "/agent stop " + task.id, "Остановить только эту задачу"));
    }

    private static Component reportButton(String label, long id, int page) {
        return button(label, "/agent last " + id + " " + page, "Открыть страницу отчёта");
    }

    private static Component button(String label, String command, String hint) {
        return Component.text(label, NamedTextColor.AQUA)
                .clickEvent(ClickEvent.runCommand(command))
                .hoverEvent(HoverEvent.showText(Component.text(hint)));
    }

    private static final class Task {
        final long id;
        final long started = System.nanoTime();
        final AtomicInteger steps = new AtomicInteger();
        final AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        CompletableFuture<QueryResult> future;

        Task(long id) { this.id = id; }
    }

    private record Report(long id, List<String> lines) {}
}
