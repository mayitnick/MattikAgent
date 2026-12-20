package org.vaylorm.mattikagent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.memory.MemoryService;
import org.vaylorm.mattikagent.workflow.WorkflowDraftCompiler;
import org.vaylorm.mattikagent.workflow.WorkflowService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.logging.Level;

/** Optional local features; never registered as model-executable admin tools. */
final class FeatureOperations implements Listener, AutoCloseable {
    private final MattikAgentPlugin plugin;
    private final boolean memoryOn = Boolean.getBoolean("mattikagent.memory.enabled");
    private final boolean workflowOn = Boolean.getBoolean("mattikagent.workflows.enabled");
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "MattikAgent-local-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService commands = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8), r -> {
        Thread t = new Thread(r, "MattikAgent-local-commands");
        t.setDaemon(true);
        return t;
    });
    private volatile MemoryService memory;
    private volatile WorkflowService workflows;
    private volatile boolean closed;

    FeatureOperations(MattikAgentPlugin plugin) { this.plugin = plugin; }

    void start() {
        if (!memoryOn && !workflowOn) return;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        timer.execute(() -> {
            try {
                Path root = plugin.getServerRoot().toPath().toRealPath();
                String configured = System.getProperty("mattikagent.state.dir", "").strip();
                Path directory = configured.isEmpty()
                        ? root.resolveSibling(root.getFileName() + "-mattikagent-state")
                        : Path.of(configured);
                if (!directory.isAbsolute() || directory.normalize().startsWith(root)) {
                    throw new IllegalArgumentException("State path must be absolute and outside the server directory.");
                }
                Path parent = directory.normalize().getParent().toRealPath();
                Path canonical = parent.resolve(directory.normalize().getFileName());
                if (canonical.startsWith(root) || Files.isSymbolicLink(canonical)) {
                    throw new IllegalArgumentException("Invalid state directory.");
                }
                Files.createDirectories(canonical);
                Path state = canonical.toRealPath();
                if (state.startsWith(root)) throw new IllegalArgumentException("Invalid state directory.");
                if (memoryOn) {
                    try {
                        Path db = state.resolve("memory.db");
                        if (Files.isSymbolicLink(db)) throw new IllegalArgumentException("Memory path is a symbolic link.");
                        var opened = MemoryService.open(db);
                        memory = opened;
                        if (closed) opened.close();
                    } catch (Exception e) {
                        plugin.getLogger().warning("MattikAgent: память недоступна (" + e.getClass().getSimpleName() + ").");
                    }
                }
                if (workflowOn && !closed) {
                    Path stateFile = state.resolve("workflows.json");
                    if (Files.isSymbolicLink(stateFile)) throw new IllegalArgumentException("Workflow path is a symbolic link.");
                    var opened = new WorkflowService(stateFile, Clock.systemUTC(), WorkflowService.noSource());
                    workflows = opened;
                    if (closed) opened.close();
                }
            } catch (Exception e) {
                plugin.getLogger().warning("MattikAgent: локальные функции не запущены (" + e.getClass().getSimpleName() + ").");
            }
        });
        timer.scheduleWithFixedDelay(() -> {
            var service = workflows;
            if (service != null && !closed) {
                try { service.tick(); }
                catch (java.io.IOException | RuntimeException e) { plugin.getLogger().warning("MattikAgent: ошибка тика workflow."); }
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    String recall(String query) {
        var service = memory;
        if (service == null || closed) return "";
        try { return service.recall(query); }
        catch (SQLException | IllegalArgumentException e) { return ""; }
    }

    // Ordinary Bukkit dispatch (including the legacy console tool) does not enter this handler.
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onOperatorCommand(PlayerCommandPreprocessEvent event) {
        String[] parts = event.getMessage().strip().split("\\s+", 3);
        if (parts.length < 2) return;
        String label = parts[0].toLowerCase(Locale.ROOT);
        if (!List.of("/agent", "/ai", "/magent", "/mattikagent:agent").contains(label)) return;
        String topic = parts[1].toLowerCase(Locale.ROOT);
        if ((!topic.equals("workflow") || !workflowOn) && (!topic.equals("memory") || !memoryOn)) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        if (!player.hasPermission("mattikagent.admin")) {
            player.sendMessage(Component.text("Нет прав MattikAgent."));
            return;
        }
        UUID id = player.getUniqueId();
        String args = parts.length == 3 ? parts[2].strip() : "";
        try {
            commands.execute(() -> {
                if (closed || Thread.currentThread().isInterrupted()) return;
                String response;
                try {
                    response = "memory".equals(topic) ? memory(args) : workflow(id, args);
                } catch (IllegalArgumentException ex) {
                    response = ex.getMessage();
                } catch (Exception ex) {
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    plugin.getLogger().log(Level.FINE, "Локальная операция MattikAgent не выполнена: {0}", ex.getClass().getSimpleName());
                    response = "Локальная операция не выполнена. Попробуй позже.";
                }
                respond(id, response);
            });
        } catch (RejectedExecutionException e) {
            player.sendMessage(Component.text("Очередь MattikAgent занята. Попробуй позже."));
        }
    }

    private String workflow(UUID actor, String args) throws Exception {
        var service = workflows;
        if (service == null) return "Workflow пока недоступны.";
        String request = UUID.randomUUID().toString();
        if (args.startsWith("draft ")) {
            var config = plugin.getAgentConfig();
            var compiler = new WorkflowDraftCompiler(Clock.systemUTC(), config.getDialogueZone(), (instruction, text) -> {
                JsonArray messages = new JsonArray();
                messages.add(message("system", instruction));
                messages.add(message("user", text));
                return new LLMClient(config, plugin.getLogger()).chat(messages, null, "none").getContent();
            });
            args = compiler.compile(args.substring(6).strip());
        }
        if (closed || Thread.currentThread().isInterrupted()) return "Плагин останавливается.";
        return service.handle("player:" + actor, request, args);
    }

    private static JsonObject message(String role, String content) {
        JsonObject value = new JsonObject();
        value.addProperty("role", role);
        value.addProperty("content", content);
        return value;
    }

    private String memory(String args) throws SQLException {
        var service = memory;
        if (service == null) return "Память пока недоступна.";
        String[] split = args.split("\\s+", 2);
        String val = split.length == 2 ? split[1] : "";
        return switch (split[0].toLowerCase(Locale.ROOT)) {
            case "remember" -> {
                String[] fields = val.split("\\|", -1);
                if (fields.length < 3 || fields.length > 5) {
                    throw new IllegalArgumentException("Формат: memory remember ключ | заголовок | факт | алиасы через запятую | источник");
                }
                List<String> aliases = fields.length >= 4 ? Arrays.stream(fields[3].split(","))
                        .map(String::strip).filter(s -> !s.isEmpty()).toList() : List.of();
                var stored = service.remember(fields[0].strip(), fields[1].strip(), fields[2].strip(),
                        aliases, fields.length == 5 ? fields[4].strip() : "оператор Minecraft");
                yield "Запомнил: " + stored.subjectKey() + " · " + stored.title();
            }
            case "search" -> {
                var entries = service.search(val, 4);
                if (entries.isEmpty()) yield "Подходящих записей нет.";
                yield String.join("\n", entries.stream().map(entry -> entry.subjectKey() + " · " + entry.title()
                        + ": " + clip(entry.body(), 360) + " (источник: " + entry.sourceRef() + ")").toList());
            }
            case "forget" -> service.forget(val.strip()) ? "Запись удалена." : "Запись не найдена.";
            default -> "/agent memory remember|search|forget. Храни только общие нечувствительные факты.";
        };
    }

    private void respond(UUID id, String answer) {
        if (closed || !plugin.isEnabled()) return;
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Player player = plugin.getServer().getPlayer(id);
                if (player != null && player.isOnline() && player.hasPermission("mattikagent.admin")) {
                    String text = clip(answer == null ? "" : answer, 5000);
                    for (String line : text.split("\\R")) player.sendMessage(Component.text(line));
                }
            });
        } catch (IllegalStateException ignored) {
            // Plugin may have stopped between the background completion and scheduling.
        }
    }

    private static String clip(String value, int max) {
        if (value.length() <= max) return value;
        int cut = max - 1;
        if (Character.isHighSurrogate(value.charAt(cut - 1))) cut--;
        return value.substring(0, cut) + "…";
    }

    @Override public void close() {
        closed = true;
        commands.shutdownNow();
        timer.shutdownNow();
        var cleanup = new Thread(() -> {
            try { if (workflows != null) workflows.close(); } catch (Exception ignored) { }
            try { if (memory != null) memory.close(); } catch (Exception ignored) { }
        }, "MattikAgent-local-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
    }
}
