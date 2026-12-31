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
import org.vaylorm.mattikagent.agent.TaskPresentation;
import org.vaylorm.mattikagent.agent.QueryResult;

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
    private final org.vaylorm.mattikagent.linked.PaperPrivateAgentChat privateChat;

    public AgentCommand(MattikAgentPlugin plugin, AgentEngine agentEngine) {
        this.plugin = plugin;
        this.agentEngine = agentEngine;
        this.gameTasks = new GameAgentTasks(plugin, agentEngine);
        this.privateChat = plugin == null ? null : new org.vaylorm.mattikagent.linked.PaperPrivateAgentChat(
                plugin, () -> plugin.getAgentConfig().isPrivateAgentChatEnabled(), gameTasks::start,
                () -> org.vaylorm.mattikagent.linked.DiscordSrvChatSafety.safe(plugin));
    }

    public boolean hasLocalTask(java.util.UUID player) { return gameTasks.busy(player); }
    public void clearPrivateChat() { if (privateChat != null) privateChat.clear(); }
    public void closePrivateChat() { if (privateChat != null) privateChat.close(); }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("mattikagent.admin")) {
            sender.sendMessage(Component.text("❌ У вас нет прав для использования MattikAgent.", NamedTextColor.RED));
            return true;
        }

        if (args.length == 0) {
            sender.sendMessage(Component.text("🦊 === MattikAgent (Paper 1.21.1) ===", NamedTextColor.GOLD));
            sender.sendMessage(Component.text("/" + label + " ask <запрос> - Отправить запрос агенту", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " steer <номер задачи> <уточнение> - Уточнить текущую задачу", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " last - Последний отчёт в игре", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " pause - Сохранить задачу и промежуточный итог", NamedTextColor.YELLOW));
            sender.sendMessage(Component.text("/" + label + " resume [идентификатор] [результат проверки] - Продолжить сохранённую задачу", NamedTextColor.YELLOW));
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
            case "webpanel" -> {
                if(org.vaylorm.mattikagent.tools.impl.ExecuteCommandTool.isAgentDispatchInProgress()){
                    sender.sendMessage(Component.text("Панель доступна только интерактивному оператору, не инструменту агента.",NamedTextColor.RED));break;
                }
                if(sender instanceof Player player&&!player.hasPermission("mattikagent.webpanel")){
                    sender.sendMessage(Component.text("Нет отдельного права доступа к панели диагностики.",NamedTextColor.RED));break;
                }
                if(!(sender instanceof Player)&&sender!=org.bukkit.Bukkit.getConsoleSender()){
                    sender.sendMessage(Component.text("Доступ только администратору в игре или локальной консоли.",NamedTextColor.RED));break;
                }
                if(args.length>1&&!plugin.consumeInteractivePanelCommand(sender,args)){
                    sender.sendMessage(Component.text("Подтверждение доступно только из вручную введённой команды.",NamedTextColor.RED));break;
                }
                var panel=plugin.getDeveloperPanel();
                if(panel==null||panel.isClosed()){
                    sender.sendMessage(Component.text("Временная панель выключена. Проверьте developer_panel в config.yml и параметры запуска.",NamedTextColor.GRAY));break;
                }
                if(args.length==3&&"approve".equalsIgnoreCase(args[1])){
                    boolean ok=panel.approve(args[2]);
                    sender.sendMessage(Component.text(ok?"Браузер подтверждён. Вернитесь на страницу панели.":"Код неверный, просрочен или уже использован.",ok?NamedTextColor.GREEN:NamedTextColor.RED));
                }else if(args.length==2&&"revoke".equalsIgnoreCase(args[1])){
                    panel.revokeAll();sender.sendMessage(Component.text("Все браузерные коды и сессии отозваны. Ключ окружения не изменён.",NamedTextColor.YELLOW));
                }else if(args.length==2&&"stop".equalsIgnoreCase(args[1])){
                    panel.close();sender.sendMessage(Component.text("Панель остановлена, доступ отозван.",NamedTextColor.YELLOW));
                }else if(args.length==1){
                    String url=panel.baseUrl()+"/";
                    sender.sendMessage(Component.text("Открыть панель диагностики: "+url,NamedTextColor.GOLD)
                            .clickEvent(net.kyori.adventure.text.event.ClickEvent.openUrl(url)));
                    sender.sendMessage(Component.text("На странице получите код для /agent webpanel approve CODE.",NamedTextColor.GRAY));
                }else sender.sendMessage(Component.text("/agent webpanel [approve CODE | revoke | stop]",NamedTextColor.YELLOW));

            }
            case "steer" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(Component.text("Уточнение доступно автору активной задачи в игре.", NamedTextColor.GRAY));
                } else if (args.length < 3) {
                    sender.sendMessage(Component.text("Используйте /agent steer <номер задачи> <текст>", NamedTextColor.YELLOW));
                } else {
                    gameTasks.steer(p, args[1], String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)));
                }
            }
            case "context" -> {
                if (sender instanceof Player p) gameTasks.showContext(p);
                else if (agentEngine != null) {
                    var summary = agentEngine.getProjectContextSummary("console");
                    sender.sendMessage(Component.text(summary.available()
                            ? "Контекст проекта: " + summary.retainedUserTurns() + " сообщений · " + summary.historicalReceipts() + " прошлых операций"
                            : "Контекст проекта пока недоступен.", NamedTextColor.GRAY));
                }
            }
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
            case "resume", "continue" -> {
                if(agentEngine==null){sender.sendMessage(Component.text("Агент недоступен.",NamedTextColor.RED)); break;}
                String requested=args.length>1?args[1]:null;
                String feedback=args.length>2?String.join(" ",java.util.Arrays.copyOfRange(args,2,args.length)):"";
                if(sender instanceof Player player) { gameTasks.resume(player,requested,feedback); break; }
                String id=requested==null?agentEngine.latestPausedTaskId("console","console").orElse(""):requested;
                if(!id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")){
                    sender.sendMessage(Component.text("Нет подходящей сохранённой задачи.",NamedTextColor.GRAY));break;
                }
                var control=new AgentEngine.PlayerTaskControl();
                agentEngine.resumeQueryWithResult("console",id,sender.getName()+" (консоль)",null,
                        agentEngine.captureDialogueTurn("console",""),control,feedback).whenComplete((result,error)->
                        sendConsoleResult(sender,result,error,control));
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
                    sender.sendMessage(Component.text("  • " + s.name() + " [" + s.status() + "]", NamedTextColor.YELLOW)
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
                var skill = agentEngine.getSkillManager().loadSkill(skillName);
                if (skill == null) {
                    sender.sendMessage(Component.text("❌ Скилл '" + skillName + "' не найден.", NamedTextColor.RED));
                    return true;
                }
                sender.sendMessage(Component.text("📖 Навык " + skillName + " [" + skill.info().status() + "] версия " + skill.info().version().substring(0, 12) + ":\n" + skill.content(), NamedTextColor.GOLD));
            }
            case "skillverify" -> {
                // The AI's command tool dispatches as console, not an interactive administrator.
                if (!(sender instanceof Player) || !sender.hasPermission("mattikagent.skillreview")) {
                    sender.sendMessage(Component.text("Проверка скилла доступна администратору лично в игре (не консоли агента).", NamedTextColor.RED));
                    return true;
                }
                if (args.length < 4) {
                    sender.sendMessage(Component.text("Сначала /agent skill <id>, затем /agent skillverify <id> <версия из просмотра> <краткое доказательство проверки>", NamedTextColor.YELLOW));
                    return true;
                }
                String evidence = String.join(" ", java.util.Arrays.copyOfRange(args, 3, args.length));
                var result = agentEngine.getSkillManager().verify(args[1], args[2], sender.getName(), evidence);
                sender.sendMessage(Component.text(result.success() ? "Навык " + result.info().name() + " подтверждён для текущего набора JAR." : "Не подтверждён: " + result.error(), result.success() ? NamedTextColor.GREEN : NamedTextColor.RED));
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
            case "chat" -> {
                if (sender instanceof Player p && privateChat != null) privateChat.toggle(p);
                else sender.sendMessage(Component.text("Личный чат агента доступен только в игре.", NamedTextColor.GRAY));
            }
            case "linked" -> {
                if (!(sender instanceof Player p) || plugin.getLinkedHud() == null) {
                    sender.sendMessage(Component.text("Связанные задачи Discord недоступны.", NamedTextColor.GRAY));
                    break;
                }
                if (args.length < 3 || !args[1].equalsIgnoreCase("resume")) {
                    sender.sendMessage(Component.text("Используй /agent linked resume <ID задачи> [уточнение]. "
                            + "Это продолжит исходную задачу в Discord, а не личную игровую историю."));
                    break;
                }
                String feedback = args.length < 4 ? "" : String.join(" ", java.util.Arrays.copyOfRange(args, 3, args.length));
                if (feedback.length() > 2000) {
                    sender.sendMessage(Component.text("Уточнение не должно превышать 2000 символов."));
                    break;
                }
                plugin.getLinkedHud().requestResume(p,args[2],feedback,
                        (route,text) -> plugin.getDiscordManager().resumeLinked(route,text));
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
                var control=new AgentEngine.PlayerTaskControl();
                agentEngine.processQueryWithResult(sessionId, query, authorContext, null,
                        agentEngine.captureDialogueTurn(sessionId, ""),control).whenComplete((result,error)->
                        sendConsoleResult(sender,result,error,control));
            }
            default -> sender.sendMessage(Component.text("Неизвестная подкоманда. Используйте /" + label, NamedTextColor.RED));
        }

        return true;
    }

    private void sendConsoleResult(CommandSender sender,QueryResult result,Throwable error,AgentEngine.PlayerTaskControl control){
        plugin.getServer().getScheduler().runTask(plugin,()->{
            String id=control.taskId();
            String body=result==null?"":java.util.Objects.toString(result.content(),"");
            if(id==null||id.isBlank())id=java.util.UUID.randomUUID().toString();
            if(error!=null)plugin.getLogger().warning("MattikAgent console task "+id+" failed: "+TaskPresentation.unwrap(error).getClass().getSimpleName());
            if(error!=null||result==null||control.state()==AgentEngine.PlayerTaskState.ERROR)
                body=TaskPresentation.errorText(error,control.terminalReason(),id)+(body.isBlank()?"":"\n\n"+body);
            if(control.resumable()&&control.state()!=AgentEngine.PlayerTaskState.WAITING_VERIFICATION)
                body+="\nПродолжить: /agent resume "+id;
            if(control.resumable()&&control.state()==AgentEngine.PlayerTaskState.WAITING_VERIFICATION)
                body=TaskPresentation.verificationNotice()+"\n\n"+body+"\nСообщить результат: /agent resume "+id+" <что получилось>";
            sender.sendMessage(Component.text("🦊 "+(error!=null||result==null?"Ошибка":(control.state()==AgentEngine.PlayerTaskState.WAITING_VERIFICATION?"Готово к проверке в игре":control.state().label()))+"\n"+body,NamedTextColor.GOLD));
        });
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("mattikagent.admin")) {
            return List.of();
        }

        if (args.length == 1) {
            List<String> subs = List.of("ask", "reply", "steer", "task", "last", "context", "status", "clear", "compact", "model", "reload", "skills", "skill", "skillverify", "rollback", "quota", "stop", "softstop", "pause", "resume", "chat", "linked", "webpanel");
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
