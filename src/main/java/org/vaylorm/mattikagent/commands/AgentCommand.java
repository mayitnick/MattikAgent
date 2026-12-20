package org.vaylorm.mattikagent.commands;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.agent.AgentEngine;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class AgentCommand implements CommandExecutor, TabCompleter {

    public static final List<String> KNOWN_MODELS = List.of(
            "gemini-3.8-flash-high",
            "gemini-3.8-flash-medium",
            "gemini-3.8-flash-low",
            "gemini-3.7-flash",
            "gemini-3.5-flash",
            "gemini-2.5-pro",
            "gemini-2.5-flash",
            "claude-opus-4-6",
            "claude-sonnet-4-6",
            "gpt-oss-120b-medium"
    );

    private final MattikAgentPlugin plugin;
    private final AgentEngine agentEngine;
    private final GameAgentTasks gameTasks;

    public AgentCommand(MattikAgentPlugin plugin, AgentEngine agentEngine) {
        this.plugin = plugin;
        this.agentEngine = agentEngine;
        this.gameTasks = new GameAgentTasks(plugin, agentEngine);
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("mattikagent.admin")) {
            sender.sendMessage(Component.text("❌ У вас нет прав для использования MattikAgent.", NamedTextColor.RED));
            return true;
        }

        if (args.length == 0) {
            sender.sendMessage(Component.text("🦊 === MattikAgent (Paper 1.21.1) ===", NamedTextColor.GOLD));
            sender.sendMessage(Component.text("/" + label + " ask <запрос> - Отправить запрос агенту", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " last - Последний отчёт в игре", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " status - Статус агента и сервисов", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " clear - Очистить историю текущего диалога", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " compact - Сжать контекст диалога (Compact)", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " model [название] - Сменить модель", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " reload - Перезагрузить конфигурацию YAML", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " stop - Экстренная остановка текущей задачи", NamedTextColor.RED));
            return true;
        }

        String sub = args[0].toLowerCase();

        switch (sub) {
            case "task" -> {
                if (sender instanceof Player p) gameTasks.showStatus(p, args.length > 1 ? args[1] : null);
            }
            case "last" -> {
                if (sender instanceof Player p) {
                    try {
                        gameTasks.showReport(p, args.length > 1 ? args[1] : null, args.length > 2 ? Integer.parseInt(args[2]) : 1);
                    } catch (NumberFormatException ignored) {
                        sender.sendMessage(Component.text("Использование: /" + label + " last", NamedTextColor.GRAY));
                    }
                } else {
                    sender.sendMessage(Component.text("Последний отчёт доступен в игре.", NamedTextColor.GRAY));
                }
            }
            case "status" -> {
                if (sender instanceof Player p && gameTasks.busy(p)) gameTasks.showStatus(p, null);
                sender.sendMessage(Component.text("🦊 Статус MattikAgent:", NamedTextColor.GOLD));
                sender.sendMessage(Component.text("Режим: " + (plugin.getAgentConfig().isTigerMode() ? "🐯 Tiger (Full Cache)" : "🍃 Economy"), NamedTextColor.YELLOW));
                sender.sendMessage(Component.text("LLM Модель: " + plugin.getAgentConfig().getLlmModel(), NamedTextColor.AQUA));
                sender.sendMessage(Component.text("LLM BaseURL: " + plugin.getAgentConfig().getLlmBaseUrl(), NamedTextColor.AQUA));
                boolean discordOnline = plugin.getDiscordManager() != null && plugin.getDiscordManager().isConnected();
                sender.sendMessage(Component.text("Discord Bot: " + (discordOnline ? "В сети ✔" : "Отключен / Ожидание ✖"),
                        discordOnline ? NamedTextColor.GREEN : NamedTextColor.RED));
                String sessionId = sender instanceof org.bukkit.entity.Player p ? "player_" + p.getUniqueId() : "console";
                int historySize = agentEngine != null ? agentEngine.getHistorySize(sessionId) : 0;
                int toolCount = plugin.getToolRegistry() != null ? plugin.getToolRegistry().getAll().size() : 0;
                sender.sendMessage(Component.text("Инструментов доступно: " + toolCount, NamedTextColor.GREEN));
                sender.sendMessage(Component.text("Реплик в контексте: " + historySize, NamedTextColor.YELLOW));
            }
            case "stop", "cancel" -> {
                if (sender instanceof Player p) {
                    gameTasks.stop(p, args.length > 1 ? args[1] : null, false);
                } else if (agentEngine != null) {
                    agentEngine.cancelTask("console");
                    sender.sendMessage(Component.text("Сигнал остановки отправлен задаче консоли.", NamedTextColor.RED));
                }
            }
            case "softstop", "pause" -> {
                if (sender instanceof Player p) {
                    gameTasks.stop(p, args.length > 1 ? args[1] : null, true);
                } else if (agentEngine != null) {
                    agentEngine.requestSoftStop("console");
                    sender.sendMessage(Component.text("Сигнал мягкой остановки отправлен задаче консоли.", NamedTextColor.GOLD));
                }
            }
            case "clear" -> {
                if (sender instanceof Player p) {
                    if (gameTasks.busy(p)) {
                        sender.sendMessage(Component.text("Сначала заверши активную задачу.", NamedTextColor.YELLOW));
                        break;
                    }
                    gameTasks.forgetReport(p);
                }
                String sessionId = sender instanceof org.bukkit.entity.Player p ? "player_" + p.getUniqueId() : "console";
                if (agentEngine != null) {
                    agentEngine.clearSession(sessionId);
                }
                sender.sendMessage(Component.text("🧹 История диалога с агентом успешно очищена.", NamedTextColor.GREEN));
            }
            case "compact" -> {
                if (sender instanceof Player p && gameTasks.busy(p)) {
                    sender.sendMessage(Component.text("Сначала заверши активную задачу.", NamedTextColor.YELLOW));
                    break;
                }
                String sessionId = sender instanceof org.bukkit.entity.Player p ? "player_" + p.getUniqueId() : "console";
                if (agentEngine == null) {
                    sender.sendMessage(Component.text("Агент недоступен.", NamedTextColor.RED));
                    break;
                }
                String res = agentEngine.compactSession(sessionId);
                sender.sendMessage(Component.text(res, NamedTextColor.GREEN));
            }
            case "reload" -> {
                plugin.reloadAgentConfig();
                sender.sendMessage(Component.text("✔ Конфигурация MattikAgent (LLM, квоты, песочница) успешно перезагружена!", NamedTextColor.GREEN));
            }
            case "quota", "quotas" -> {
                if (args.length > 1 && (args[1].equalsIgnoreCase("reset") || args[1].equalsIgnoreCase("clear"))) {
                    if (plugin.getQuotaManager() != null) {
                        plugin.getQuotaManager().resetAllQuotas();
                        sender.sendMessage(Component.text("✔ Все квоты токенов успешно сброшены!", NamedTextColor.GREEN));
                    }
                    return true;
                }
                boolean enabled = plugin.getAgentConfig().isQuotasEnabled();
                sender.sendMessage(Component.text("Тарифные квоты токенов: " + (enabled ? "ВКЛЮЧЕНЫ" : "ОТКЛЮЧЕНЫ"), enabled ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
                sender.sendMessage(Component.text("Сбросить счётчики: /" + label + " quota reset", NamedTextColor.GRAY));
            }
            case "skills" -> {
                var list = agentEngine.getSkillManager().listSkills();
                if (list.isEmpty()) {
                    sender.sendMessage(Component.text("📚 База навыков агента пока пуста.", NamedTextColor.YELLOW));
                    return true;
                }
                sender.sendMessage(Component.text("📚 Доступные навыки агента (" + list.size() + " шт.):", NamedTextColor.GOLD));
                for (var s : list) {
                    sender.sendMessage(Component.text("  • " + s.name(), NamedTextColor.YELLOW)
                            .append(Component.text(" — " + s.description(), NamedTextColor.GRAY)));
                }
                sender.sendMessage(Component.text("Просмотр рецепта: /" + label + " skill <название>", NamedTextColor.AQUA));
            }
            case "skill" -> {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("Использование: /" + label + " skill <название>", NamedTextColor.RED));
                    return true;
                }
                String skillName = args[1].trim();
                String content = agentEngine.getSkillManager().loadSkillContent(skillName);
                if (content == null) {
                    sender.sendMessage(Component.text("❌ Скилл '" + skillName + "' не найден.", NamedTextColor.RED));
                    return true;
                }
                sender.sendMessage(Component.text("📖 Навык " + skillName + ":\n" + content, NamedTextColor.GOLD));
            }
            case "rollback" -> {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("Использование: /" + label + " rollback <относительный_путь>", NamedTextColor.RED));
                    return true;
                }
                String targetPath = args[1].trim();
                try {
                    File file = plugin.resolveServerPath(targetPath);
                    File restored = plugin.getBackupManager().restoreLatestBackup(file);
                    if (restored != null) {
                        sender.sendMessage(Component.text("✔ Файл '" + targetPath + "' успешно откачен из бэкапа: " + restored.getName(), NamedTextColor.GREEN));
                    } else {
                        sender.sendMessage(Component.text("❌ Резервная копия для '" + targetPath + "' не найдена.", NamedTextColor.RED));
                    }
                } catch (Exception e) {
                    sender.sendMessage(Component.text("❌ Ошибка отката: " + e.getMessage(), NamedTextColor.RED));
                }
            }
            case "model", "models" -> {
                if (args.length == 1) {
                    sender.sendMessage(Component.text("🦊 Текущая активная модель LLM: " + plugin.getAgentConfig().getLlmModel(), NamedTextColor.GOLD));
                    sender.sendMessage(Component.text("Для смены используйте: /" + label + " model <название>", NamedTextColor.YELLOW));
                    sender.sendMessage(Component.text("Популярные модели: " + String.join(", ", KNOWN_MODELS), NamedTextColor.GRAY));
                    return true;
                }
                String newModel = args[1].trim();
                plugin.setModel(newModel);
                sender.sendMessage(Component.text("✔ Модель успешно переключена на: " + newModel, NamedTextColor.GREEN));
            }
            case "ask", "reply" -> {
                if (args.length < 2) {
                    sender.sendMessage(Component.text("Использование: /" + label + " ask <ваш запрос>", NamedTextColor.RED));
                    return true;
                }
                if (agentEngine == null) {
                    sender.sendMessage(Component.text("❌ Агент не инициализирован.", NamedTextColor.RED));
                    return true;
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i < args.length; i++) {
                    sb.append(args[i]).append(" ");
                }
                String query = sb.toString().trim();
                if (sender instanceof Player player) {
                    gameTasks.start(player, query);
                    break;
                }
                sender.sendMessage(Component.text("⏳ Агент обрабатывает ваш запрос...", NamedTextColor.GRAY));

                String authorContext = sender.getName() + " (внутриигровая консоль/чат)";
                String sessionId = sender instanceof org.bukkit.entity.Player p ? "player_" + p.getUniqueId() : "console";
                agentEngine.processQueryWithResult(sessionId, query, authorContext, null,
                        agentEngine.captureDialogueTurn(sessionId, "")).thenAccept(reply ->
                        plugin.getServer().getScheduler().runTask(plugin, () ->
                                sender.sendMessage(Component.text("🦊 Ответ агента:\n" + reply.content(), NamedTextColor.GOLD))));
            }
            default -> sender.sendMessage(Component.text("Неизвестная подкоманда. Используйте /" + label, NamedTextColor.RED));
        }

        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("mattikagent.admin")) {
            return List.of();
        }

        if (args.length == 1) {
            List<String> subs = List.of("ask", "reply", "task", "last", "status", "clear", "compact", "model", "reload", "skills", "skill", "rollback", "quota", "stop", "softstop");
            List<String> matched = new ArrayList<>();
            for (String s : subs) {
                if (s.startsWith(args[0].toLowerCase())) {
                    matched.add(s);
                }
            }
            return matched;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("model")) {
            List<String> matched = new ArrayList<>();
            for (String m : KNOWN_MODELS) {
                if (m.startsWith(args[1].toLowerCase())) {
                    matched.add(m);
                }
            }
            return matched;
        }

        return List.of();
    }
}
