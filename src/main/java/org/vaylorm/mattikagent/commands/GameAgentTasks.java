package org.vaylorm.mattikagent.commands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.agent.QueryResult;
import org.vaylorm.mattikagent.agent.AgentProgressListener;
import org.vaylorm.mattikagent.agent.TaskPresentation;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** Paper-only task presentation. All map and Player access stays on the server thread. */
final class GameAgentTasks implements Listener {
    private static final String PERMISSION = "mattikagent.admin";
    private static final int MAX_REPORTS = 100;
    private static final long CHAT_PROGRESS_INTERVAL_NANOS = 4_000_000_000L;
    private final MattikAgentPlugin plugin;
    private final AgentEngine engine;
    private final Map<UUID, Task> active = new LinkedHashMap<>();
    private final Map<UUID, Report> reports = new LinkedHashMap<>();
    private BukkitTask heartbeat;
    private long nextId;

    GameAgentTasks(MattikAgentPlugin plugin, AgentEngine engine) {
        this.plugin = plugin;
        this.engine = engine;
        if (plugin != null) plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    boolean busy(Player player) {
        return busy(player.getUniqueId());
    }
    boolean busy(UUID player) { return active.containsKey(player); }

    void forgetReport(Player player) {
        reports.remove(player.getUniqueId());
    }

    void start(Player player, String query) { start(player, query, null,""); }

    void resume(Player player,String requestedId,String feedback) {
        String session="player_"+player.getUniqueId();
        String id=requestedId==null?engine.latestPausedTaskId(session,session).orElse(""):requestedId;
        if(!id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")){
            player.sendMessage(Component.text("Нет подходящей сохранённой задачи. Используй /agent resume <идентификатор>.",NamedTextColor.GRAY));
            return;
        }
        start(player,"",id,feedback);
    }

    private void start(Player player, String query, String checkpointId,String feedback) {
        UUID owner = player.getUniqueId();
        if (busy(player)) {
            player.sendMessage(Component.text("У тебя уже есть активная задача. ", NamedTextColor.YELLOW)
                    .append(controls(active.get(owner))));
            return;
        }
        Task task = new Task(++nextId);
        active.put(owner, task);
        try {
            String session="player_"+owner, author=player.getName()+" (игра)";
            AgentProgressListener listener=(status,steps)->{
                        if (status != null && (status.startsWith("Контекст проекта:") || status.startsWith("История проекта недоступна")))
                            task.memoryPhase.set(GameTaskProgress.shorten(status, 160));
                        var snapshot = GameTaskProgress.snapshot(List.copyOf(steps));
                        task.progress.updateAndGet(previous -> snapshot.total() >= previous.total() ? snapshot : previous);
                    };
            task.future=checkpointId==null
                    ? engine.processPlayerQuery(session,query,author,listener,task.control)
                    : engine.resumeQueryWithResult(session,checkpointId,author,listener,
                            engine.captureDialogueTurn(session,""),task.control,feedback);
        } catch (RuntimeException error) {
            task.future = CompletableFuture.failedFuture(error);
        }
        player.sendMessage(Component.text("🦊 Задача #" + task.id + (checkpointId==null?" принята. ":" · продолжение запрошено. "), NamedTextColor.GOLD)
                .append(controls(task)));
        refreshHud(player, task);
        if (heartbeat == null) heartbeat = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 10L, 20L);
    }

    void showContext(Player player) {
        if (engine == null) return;
        var summary = engine.getProjectContextSummary("player_" + player.getUniqueId());
        if (!summary.available()) {
            player.sendMessage(Component.text("Контекст проекта пока недоступен.", NamedTextColor.GRAY));
            return;
        }
        player.sendMessage(Component.text("Контекст проекта: ", NamedTextColor.AQUA)
                .append(Component.text(summary.retainedUserTurns() + " сообщений администратора · "
                        + summary.historicalReceipts() + " результатов прошлых операций", NamedTextColor.GRAY)));
    }

    void showStatus(Player player, String expectedId) {
        Task task = active.get(player.getUniqueId());
        if (!matches(task, expectedId)) {
            player.sendMessage(Component.text("Эта задача больше не выполняется. ", NamedTextColor.GRAY)
                    .append(button("[Последний отчёт]", "/agent last", "Открыть последний отчёт")));
            return;
        }
        player.sendMessage(statusLine(task).append(Component.space()).append(controls(task)));
        showContext(player);
        var snapshot = task.progress.get();
        if (!snapshot.recent().isEmpty()) {
            player.sendMessage(Component.text("Последние фактические операции:", NamedTextColor.GRAY));
            for (var step : snapshot.recent()) player.sendMessage(Component.text(
                    (step.receipt().icon+" ")+step.label(),
                    step.receipt()==TaskPresentation.Receipt.VERIFIED ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
        }
    }

    void stop(Player player, String expectedId, boolean soft) {
        Task task = active.get(player.getUniqueId());
        if (!matches(task, expectedId) || task.future.isDone()) {
            player.sendMessage(Component.text("Нет подходящей активной задачи для остановки.", NamedTextColor.GRAY));
            return;
        }
        if (soft) task.control.requestSummary();
        else task.control.cancel();
        player.sendMessage(Component.text(soft ? "Запрошена пауза с сохранением состояния и отчётом."
                : "Запрошена остановка. Уже выполненные действия не откатываются.", NamedTextColor.YELLOW));
    }

    void steer(Player player, String expectedId, String text) {
        Task task = active.get(player.getUniqueId());
        if (!matches(task, expectedId) || task.future.isDone()) {
            player.sendMessage(Component.text("Эта задача больше не выполняется.", NamedTextColor.GRAY));
            return;
        }
        player.sendMessage(Component.text(task.control.steer(text), NamedTextColor.AQUA));
    }

    private static void showSteering(Player player, Task task) {
        int applied = task.control.steeringStatus().applied();
        if (applied > task.steeringShown) {
            task.steeringShown = applied;
            player.sendMessage(Component.text("  #" + task.id + " · Применено уточнений: " + applied, NamedTextColor.AQUA));
        }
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
        if(!report.resumeId().isBlank())controls=controls.append(Component.space()).append(
                button("[Продолжить]","/agent resume "+report.resumeId(),"Продолжить сохранённую задачу"));
        if (pages > 1||!report.resumeId().isBlank()) player.sendMessage(controls);
    }

    private void tick() {
        Iterator<Map.Entry<UUID, Task>> iterator = active.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Task task = entry.getValue();
            Player online = plugin.getServer().getPlayer(entry.getKey());
            Player player = online != null && online.hasPermission(PERMISSION) ? online : null;
            if (player == null && online != null) { hideHud(online, task); task.control.cancel(); }
            if (online == null) task.hudVisible = false;
            if (task.future.isDone()) {
                iterator.remove();
                if (online != null) hideHud(online, task);
                finish(entry.getKey(), task, player);
            } else if (player != null) {
                refreshHud(player, task);
                showMemoryPhase(player, task);
                showMilestone(player, task);
                showSteering(player, task);
            }
        }
        if (active.isEmpty()) {
            heartbeat.cancel();
            heartbeat = null;
        }
    }

    private void finish(UUID owner, Task task, Player player) {
        QueryResult result = null;
        Throwable failure=null;
        try {
            result = task.future.join(); // Only called after isDone; never blocks the server thread.
        } catch (RuntimeException error) {
            failure=error;
            plugin.getLogger().warning("In-game MattikAgent task "+diagnosticId(task)+" failed: "+TaskPresentation.unwrap(error).getClass().getSimpleName());
        }
        var state = result == null ? AgentEngine.PlayerTaskState.ERROR : task.control.state();
        int steps = result == null || result.steps() == null ? task.progress.get().total() : result.steps().size();
        String body = result == null ? "" : java.util.Objects.toString(result.content(),"");
        boolean resumable=task.control.resumable() && task.control.taskId()!=null && !task.control.taskId().isBlank();
        boolean waiting=resumable && state==AgentEngine.PlayerTaskState.WAITING_VERIFICATION;
        String resumeId=resumable?task.control.taskId():"";
        if (state == AgentEngine.PlayerTaskState.ERROR) {
            body=TaskPresentation.errorText(failure,task.control.terminalReason(),diagnosticId(task))
                    +(body.isBlank()?"":"\n\n"+body);
        } else if (state == AgentEngine.PlayerTaskState.STOPPED && body.isBlank()) {
            body = "Задача остановлена. Уже выполненные действия не откатываются.";
        }
        if(waiting)body=TaskPresentation.verificationNotice()+"\n\n"+body+"\n\nСообщить результат: /agent resume "+resumeId+" <что получилось>";
        else if(!resumeId.isBlank()) body=TaskPresentation.pauseReason(task.control.terminalReason())+"\n\n"+body+"\n\nПродолжить сохранённую задачу: /agent resume "+resumeId;
        var steering = task.control.steeringStatus();
        TaskPresentation.Counts evidence=result!=null&&result.steps()!=null?TaskPresentation.counts(result.steps()):task.progress.get().evidence();
        String report = (waiting?"Готово к проверке в игре":state.label()) + "\n\n" + body
                +"\n\nПодробности: "+evidence.compact()+" · "+elapsed(task)
                +"\nПроверки не являются доказательством выполнения всей цели.";
        if (steering.accepted() > 0) report += "\n\nУточнения: принято " + steering.accepted()
                + " · применено " + steering.applied() + " · не применено " + (steering.accepted() - steering.applied());
        if (result != null && result.hasSteps()) {
            StringBuilder details = new StringBuilder("\n\nРезультаты инструментов:");
            result.steps().stream().limit(120).forEach(step -> details.append("\n")
                    .append(TaskPresentation.receipt(step).icon).append(" ").append(GameTaskProgress.label(step)));
            if (steps > 120) details.append("\nОстальных шагов: ").append(steps - 120);
            report += details;
        }
        reports.remove(owner);
        reports.put(owner, new Report(task.id, GameTaskText.reportLines(report),resumeId));
        if (reports.size() > MAX_REPORTS) reports.remove(reports.keySet().iterator().next());
        if (player != null) {
            showMemoryPhase(player, task);
            showSteering(player, task);
            Component finishLine=Component.text("🦊 #" + task.id + " " + (waiting?"Готово к проверке в игре":state.label()) + " · "
                    + elapsed(task) + " ", NamedTextColor.GOLD).append(reportButton("[Отчёт]",task.id,1));
            if(!resumeId.isBlank())finishLine=finishLine.append(Component.space()).append(
                    button("[Продолжить]","/agent resume "+resumeId,"Продолжить сохранённую задачу"));
            player.sendMessage(finishLine);
            if(waiting){
                // First page is actionable test guidance; full result and diagnostics
                // remain available through the report without flooding the game chat.
                var lines=GameTaskText.reportLines(body);
                for(String line:lines.stream().filter(l->!l.isBlank()).limit(7).toList())
                    player.sendMessage(Component.text(line,NamedTextColor.GRAY));
            }else{
                String summary=GameTaskText.preview(body);
                if(!summary.isBlank())player.sendMessage(Component.text(summary,NamedTextColor.GRAY));
            }
        }
    }

    private static String diagnosticId(Task task) {
        String id=task.control.taskId();
        return id==null||id.isBlank()?"game-"+task.id:id;
    }

    private static boolean matches(Task task, String expectedId) {
        return task != null && (expectedId == null || Long.toString(task.id).equals(expectedId));
    }

    private static Component statusLine(Task task) {
        String stage = task.control.isStopping() ? "Остановка…" : task.control.phase();
        var progress = task.progress.get();
        return Component.text("#" + task.id + " · " + GameTaskProgress.shorten(stage, 50)
                        + " · " + progress.counts() + " · " + elapsed(task), NamedTextColor.GOLD);
    }

    private static void refreshHud(Player player, Task task) {
        // Indeterminate activity indicator: no fictional percent complete.
        String stage = task.control.isStopping() ? "Остановка…" : task.control.phase();
        task.bar.name(Component.text("MATTIK · #" + task.id + " · " + GameTaskProgress.shorten(stage, 60)
                + " · " + elapsed(task), NamedTextColor.WHITE));
        task.bar.color(task.control.isStopping() ? BossBar.Color.RED : BossBar.Color.YELLOW);
        if (!task.hudVisible) {
            player.showBossBar(task.bar);
            task.hudVisible = true;
        }
        var progress = task.progress.get();
        player.sendActionBar(Component.text(GameTaskProgress.shorten(progress.last(), 65)
                + " · " + progress.counts(), progress.failed() > 0 ? NamedTextColor.YELLOW : NamedTextColor.GOLD));
    }

    private static void hideHud(Player player, Task task) {
        if (task.hudVisible) {
            player.hideBossBar(task.bar);
            task.hudVisible = false;
            player.sendActionBar(Component.empty());
        }
    }

    private static void showMemoryPhase(Player player, Task task) {
        String actual = task.memoryPhase.get();
        if (!task.memoryShown && actual != null && !actual.isBlank()) {
            task.memoryShown = true;
            player.sendMessage(Component.text("  " + actual, NamedTextColor.AQUA));
        }
    }

    private static void showMilestone(Player player, Task task) {
        var progress = task.progress.get();
        long now = System.nanoTime();
        if (progress.total() <= task.lastReportedStep || now - task.lastMilestone < CHAT_PROGRESS_INTERVAL_NANOS) return;
        task.lastMilestone = now;
        int newCount = progress.total() - task.lastReportedStep;
        task.lastReportedStep = progress.total();
        player.sendMessage(Component.text("  #" + task.id + " · +" + newCount + " операций · "
                + progress.last(), NamedTextColor.GRAY));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Task task = active.get(event.getPlayer().getUniqueId());
        if (task != null) hideHud(event.getPlayer(), task);
    }

    @EventHandler
    public void onDisable(PluginDisableEvent event) {
        if (event.getPlugin() != plugin) return;
        for (var entry : active.entrySet()) {
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player != null) hideHud(player, entry.getValue());
            entry.getValue().control.cancel();
        }
        active.clear();
        if (heartbeat != null) { heartbeat.cancel(); heartbeat = null; }
    }

    private static String elapsed(Task task) {
        long seconds = Math.max(0, (System.nanoTime() - task.started) / 1_000_000_000L);
        return seconds >= 60 ? (seconds / 60) + " мин " + (seconds % 60) + " с" : seconds + " с";
    }

    private static Component controls(Task task) {
        return button("[Статус]", "/agent task " + task.id, "Последние операции и ход работы")
                .append(Component.space())
                .append(button("[Контекст]", "/agent context", "Сколько данных проекта сохранено"))
                .append(Component.space())
                .append(Component.text("[Уточнить]", NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.suggestCommand("/agent steer " + task.id + " "))
                        .hoverEvent(HoverEvent.showText(Component.text("Добавить уточнение к этой задаче без остановки"))))
                .append(Component.space())
                .append(button("[Пауза]", "/agent softstop " + task.id, "Сохранить задачу и промежуточный итог"))
                .append(Component.space())
                .append(button("[Стоп]", "/agent stop " + task.id, "Остановить только эту задачу; изменения не откатываются"));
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
        final AtomicReference<GameTaskProgress.Snapshot> progress = new AtomicReference<>(GameTaskProgress.snapshot(List.of()));
        final BossBar bar = BossBar.bossBar(Component.text("MATTIK"), 1f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        final AtomicReference<String> memoryPhase = new AtomicReference<>();
        boolean memoryShown;
        int steeringShown;
        boolean hudVisible;
        int lastReportedStep;
        long lastMilestone = started - CHAT_PROGRESS_INTERVAL_NANOS;
        final AgentEngine.PlayerTaskControl control = new AgentEngine.PlayerTaskControl();
        CompletableFuture<QueryResult> future;

        Task(long id) { this.id = id; }
    }

    private record Report(long id, List<String> lines, String resumeId) {}
}
