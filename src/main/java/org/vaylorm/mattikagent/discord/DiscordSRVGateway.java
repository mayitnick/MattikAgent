package org.vaylorm.mattikagent.discord;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.api.Subscribe;
import github.scarsz.discordsrv.api.events.DiscordGuildMessageReceivedEvent;
import github.scarsz.discordsrv.api.events.DiscordReadyEvent;
import github.scarsz.discordsrv.dependencies.jda.api.EmbedBuilder;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.components.Button;
import github.scarsz.discordsrv.dependencies.jda.api.events.interaction.ButtonClickEvent;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Member;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Message;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Role;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import github.scarsz.discordsrv.dependencies.jda.api.entities.User;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.agent.DialogueTurn;
import org.vaylorm.mattikagent.agent.QueryResult;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.discord.publish.DiscordPublish;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Шлюз Discord на базе официального API плагина DiscordSRV.
 * Включает Live Action Stepper, проверку 5-часовых квот и защиту от 429.
 */
public class DiscordSRVGateway implements DiscordGateway {

    private final MattikAgentPlugin plugin;
    private final AgentEngine agentEngine;
    private final AttachmentReview attachmentReview;
    private final AgentConfig config;
    private final SecurityManager securityManager;
    private final TokenQuotaManager quotaManager;
    private final Logger logger;
    private final DiscordTaskFlow taskFlow = new DiscordTaskFlow();
    private boolean subscribed = false;
    private final DiscordPublish publishing;
    private github.scarsz.discordsrv.dependencies.jda.api.JDA buttonJda;
    private final github.scarsz.discordsrv.dependencies.jda.api.hooks.ListenerAdapter buttonListener =
            new github.scarsz.discordsrv.dependencies.jda.api.hooks.ListenerAdapter() {
                @Override public void onButtonClick(ButtonClickEvent event) { onTaskButton(event); }
            };

    private synchronized void registerButtons() {
        var jda = DiscordSRV.getPlugin().getJda();
        if (jda == null || jda == buttonJda) return;
        unregisterButtons();
        jda.addEventListener(buttonListener);
        buttonJda = jda;
    }

    private synchronized void unregisterButtons() {
        if (buttonJda != null) {
            buttonJda.removeEventListener(buttonListener);
            buttonJda = null;
        }
    }


    public DiscordSRVGateway(MattikAgentPlugin plugin, AgentEngine agentEngine, AgentConfig config, SecurityManager securityManager, TokenQuotaManager quotaManager, Logger logger) {
        this.plugin = plugin;
        this.agentEngine = agentEngine;
        this.config = config;
        this.securityManager = securityManager;
        this.quotaManager = quotaManager;
        this.logger = logger;
        this.attachmentReview = new AttachmentReview(config, logger);
        this.publishing = new DiscordPublish(plugin, securityManager, quotaManager);
        this.taskFlow.setObserver(new DiscordTaskFlow.Observer() {
            @Override public void accepted(DiscordTaskFlow.Task task) {
                var bridge = plugin.getLinkedContinuity();
                if (bridge == null) return;
                bridge.track(task.id(), new org.vaylorm.mattikagent.linked.DiscordTaskScope(
                        task.guild, task.channel, task.owner), task.control()::taskId,
                        task.control()::totalTokens, task.control()::totalTokens, task::completedOperations);
            }
            @Override public void finished(DiscordTaskFlow.Task task, QueryResult result, Throwable error) {
                var bridge = plugin.getLinkedContinuity();
                var hud = plugin.getLinkedHud();
                if (bridge == null || hud == null) return;
                var state = task.control().state();
                boolean resumable = task.control().resumable() && DiscordTaskFlow.isTaskId(task.control().taskId());
                String label = error != null || result == null ? "Ошибка" : state.label();
                String body = error != null || result == null ? "Задача не завершилась; проверь исходный отчёт в Discord."
                        : java.util.Objects.toString(result.content(),"");
                if (resumable && DiscordTaskFlow.isTaskId(task.control().taskId()))
                    body += "\n/agent linked resume " + task.control().taskId() + " [уточнение]";
                bridge.finish(task.id(),label,body,resumable,result == null ? 0L : result.totalTokens())
                        .ifPresent(hud::mirrorTerminal);
            }
        });
    }

    @Override
    public void start() {
        try {
            DiscordSRV.api.subscribe(this);
            subscribed = true;
            logger.info("✔ [DiscordSRVGateway] Успешно подключен к DiscordSRV API!");
            if (DiscordSRV.isReady && DiscordSRV.getPlugin().getJda() != null) {
                registerButtons();
                logger.info("✔ [DiscordSRVGateway] Сессия DiscordSRV готова. Слушаем каналы: " + config.getChannelIds());
            } else {
                logger.info("⏳ [DiscordSRVGateway] В ожидании готовности бота DiscordSRV...");
            }
        } catch (Exception e) {
            logger.severe("[DiscordSRVGateway] Ошибка подписки на DiscordSRV API: " + e.getMessage());
        }
    }

    @Override
    public void shutdown() {
        unregisterButtons();
        publishing.close();
        attachmentReview.stopAll();
        taskFlow.close();
        if (subscribed) {
            try {
                DiscordSRV.api.unsubscribe(this);
                subscribed = false;
                logger.info("[DiscordSRVGateway] Успешно отписан от DiscordSRV API.");
            } catch (Exception e) {
                logger.warning("[DiscordSRVGateway] Ошибка при отписке: " + e.getMessage());
            }
        }
    }

    @Override
    public boolean isConnected() {
        return subscribed && DiscordSRV.isReady && DiscordSRV.getPlugin().getJda() != null;
    }

    @Subscribe
    public void onDiscordReady(DiscordReadyEvent event) {
        registerButtons();
        logger.info("✔ [DiscordSRVGateway] Получено событие DiscordReadyEvent. JDA активен.");
    }

    @Subscribe
    public void onGuildMessageReceived(DiscordGuildMessageReceivedEvent event) {
        if (event.getAuthor().isBot()) {
            return;
        }

        String channelId = event.getChannel().getId();
        if (!config.getChannelIds().isEmpty() && !config.getChannelIds().contains(channelId)) {
            return;
        }

        Member member = event.getMember();
        User author = event.getAuthor();
        String userId = author.getId();

        List<String> userRoles = new ArrayList<>();
        if (member != null) {
            for (Role role : member.getRoles()) {
                userRoles.add(role.getId());
                userRoles.add(role.getName());
            }
        }

        if (!securityManager.isUserAllowed(userId, userRoles)) return;

        TextChannel channel = event.getChannel();

        if (!config.isAllowPublicChannel() && event.getGuild().getPublicRole().hasPermission(channel, github.scarsz.discordsrv.dependencies.jda.api.Permission.VIEW_CHANNEL)) {
            channel.sendMessage("⚠️ **Защита безопасности MattikAgent:** Канал <#" + channelId + "> доступен роли `@everyone`!\n" +
                    "Агент обладает доступом к консоли сервера и отключен от публичных каналов для защиты от несанкционированного доступа.\n" +
                    "🔒 *Сделайте этот канал приватным (только для Администраторов) или укажите `allow_public_channel: true` в `plugins/MattikAgent/config.yml`.*").queue();
            return;
        }

        String content = event.getMessage().getContentRaw().trim();
        boolean hasAttachments = !event.getMessage().getAttachments().isEmpty();
        if (content.isEmpty() && !hasAttachments) return;
        var reference=event.getMessage().getMessageReference();
        boolean exactReference=reference!=null&&channelId.equals(reference.getChannelId())
                &&event.getGuild().getId().equals(reference.getGuildId());
        boolean legacyFix=content.matches("(?is)^!fix(?:\\s.*)?$");
        boolean verificationReply=exactReference&&taskFlow.isVerificationReply(event.getGuild().getId(),
                channelId,reference.getMessageId());
        if (legacyFix||verificationReply) {
            String feedback=legacyFix?content.substring(4).strip():content;
            var v=exactReference?taskFlow.claimFixReply(event.getGuild().getId(),channelId,
                    reference.getMessageId(),userId,true,feedback):null;
            String reply=v==null?"Нажмите «Нужно исправить» на своей актуальной карточке, затем ответьте на неё обычным сообщением (Reply).":
                    resumeVerification(v,channel,author.getName(),userRoles,event.getMessage().getId(),DiscordTaskFlow.fixFeedback(feedback));
            channel.sendMessage(reply).allowedMentions(List.of()).queue();
            return;
        }

        if (publishing.handle(event, content)) return;

        // 1. Проверка системных команд
        if (content.equalsIgnoreCase("!compact")) {
            if (taskFlow.hasTasks(channelId)) {
                channel.sendMessage("Дождитесь завершения задач канала; контекст активной работы не изменён.").queue();
                return;
            }
            String sessionId = "discord_" + channelId;
            channel.sendTyping().queue();
            String res = agentEngine.compactSession(sessionId);
            channel.sendMessage("🗜️ **Сжатие контекста:** " + res).queue();
            return;
        }

        if (content.matches("(?is)^!steer(?:\\s.*)?$")) {
            String[] parts = content.split("\\s+", 3);
            String answer = parts.length < 3
                    ? "Используйте кнопку «Уточнить» под задачей для команды с её идентификатором."
                    : taskFlow.textSteer(event.getGuild().getId(), channelId, userId, parts[1], parts[2], true);
            channel.sendMessage(answer).allowedMentions(List.of()).queue();
            return;
        }

        if (content.equalsIgnoreCase("!stop") || content.equalsIgnoreCase("!cancel")) {
            channel.sendMessage(taskFlow.textControl(channelId, userId, false)).queue();
            return;
        }

        if (content.equalsIgnoreCase("!softstop") || content.equalsIgnoreCase("!pause") || content.equalsIgnoreCase("!wrapup")) {
            channel.sendMessage(taskFlow.textControl(channelId, userId, true)).queue();
            return;
        }

        if (content.matches("(?is)^!resume(?:\\s.*)?$")) {
            String[] parts = content.split("\\s+", 3);
            String reply=queueResume(event.getGuild().getId(), channel, userId, author.getName(),
                    userRoles, parts.length>=2?parts[1].strip():"", event.getMessage().getId(),parts.length==3?parts[2]:"");
            channel.sendMessage(reply).allowedMentions(List.of()).queue();
            return;
        }

        if (content.equalsIgnoreCase("!clear")) {
            if (taskFlow.hasTasks(channelId)) {
                channel.sendMessage("Дождитесь завершения задач канала; контекст активной работы не изменён.").queue();
                return;
            }
            String sessionId = "discord_" + channelId;
            agentEngine.clearSession(sessionId);
            channel.sendMessage("🧹 **Память сессии в этом канале очищена.**").queue();
            return;
        }

        if (content.startsWith("!model")) {
            String[] parts = content.split("\\s+", 2);
            if (parts.length < 2) {
                EmbedBuilder eb = new EmbedBuilder();
                eb.setTitle("🤖 Выбор модели Antigravity");
                eb.setColor(new Color(59, 130, 246));
                eb.setDescription("Текущая модель: `**" + config.getLlmModel() + "**`\n\n" +
                        "**⚡ Gemini 3.x:**\n" +
                        "`gemini-3.8-flash-medium` • `gemini-3.8-flash-high` • `gemini-3.8-flash-low`\n" +
                        "`gemini-3.7-flash` • `gemini-3.5-flash`\n\n" +
                        "**💡 Переключить модель:** `!model <имя_модели>`");
                eb.setFooter("MattikAgent • Переключение на лету", null);
                channel.sendMessageEmbeds(eb.build()).queue();
            } else {
                String newModel = parts[1].trim();
                plugin.setModel(newModel);
                channel.sendMessage("✅ **Модель успешно переключена на:** `" + newModel + "`").queue();
            }
            return;
        }

        // 2. Проверка 5-часовой квоты токенов
        final TokenQuotaManager.RunReservation reservation=quotaManager==null?null:quotaManager.reserveRun(userId,userRoles);
        if (reservation != null) {
            TokenQuotaManager.QuotaCheckResult quota = reservation.quota();
            if (!quota.allowed()) {
                if(reservation.hasOutstandingReservation()){
                    channel.sendMessage("⏳ Часть вашей квоты выделена текущей задаче. Дождитесь её завершения или поставьте её на паузу, затем попробуйте ещё раз.").queue();
                    return;
                }
                EmbedBuilder limitEb = new EmbedBuilder();
                limitEb.setTitle("⏳ Лимит токенов исчерпан");
                limitEb.setColor(new Color(239, 68, 68)); // Красный

                String usedStr = TokenQuotaManager.formatTokens(quota.currentUsage());
                String limitStr = TokenQuotaManager.formatTokens(quota.limit());
                String durationStr = TokenQuotaManager.formatDuration(quota.msUntilReset());
                String clockStr = TokenQuotaManager.formatResetClock(quota.resetTimestamp());

                limitEb.setDescription(String.format(
                        "Здравствуйте, <@%s>!\n\n" +
                        "Вы израсходовали персональную квоту токенов (**%s / %s** за последние 5 часов).\n\n" +
                        "🕐 Первая порция токенов освободится через **%s** (ориентировочно в **%s**).\n\n" +
                        "💡 *Квота действует в скользящем 5-часовом окне, чтобы шлюз Antigravity не перегружался и все администраторы могли комфортно работать.*",
                        userId, usedStr, limitStr, durationStr, clockStr
                ));
                limitEb.setFooter("MattikAgent • Защита шлюза от 429", null);
                channel.sendMessageEmbeds(limitEb.build()).queue();
                return;
            }
        }

        try{
        channel.sendTyping().queue();

        String authorName = author.getName();
        String authorContext = "DiscordSRV @" + authorName + " (ID: " + userId + ")";
        logger.info("[DiscordSRVGateway] Task accepted from "+userId+" in channel "+channelId);

        String sessionId = "discord_" + channelId;

        DialogueTurn turn = agentEngine.captureDialogueTurn("discord:" + userId, event.getMessage().getId());
        List<AttachmentReview.File> attachments = event.getMessage().getAttachments().stream()
                .map(file -> new AttachmentReview.File(file.getFileName(), file.getUrl(), file.getSize()))
                .toList();

        taskFlow.submit(event.getGuild().getId(), channelId, userId, authorName, hasAttachments,
                transport(channel),
                task -> {
                    task.control().setTokenAllowance(reservation==null?-1:reservation.tokenAllowance());
                    // The click/stop callback acts only on this run; attachments have their own task key.
                    if (attachments.isEmpty()) {
                        return agentEngine.processQueryWithResult(sessionId, content, authorContext,
                                task.listener(), turn, task.control());
                    }
                    task.onAttachmentStop(() -> attachmentReview.stop(task.id()));
                    task.update("Разбор вложений", List.of());
                    return attachmentReview.submit(task.id(), content, attachments);
                }, result -> {
                    if(quotaManager!=null)quotaManager.settleRun(reservation,result==null?0:result.totalTokens());
                },config.isTigerMode()?"🐯 Tiger":"🍃 Economy",config.getLlmModel());
        }catch(RuntimeException error){
            if(quotaManager!=null)quotaManager.settleRun(reservation,0);
            logger.warning("MattikAgent admission failed: "+error.getClass().getSimpleName());
        }
    }

    /** Entry point shared by !resume and the durable pause-card button; caller has
     * rechecked channel privacy, member roles and authorization. */
    private String queueResume(String guildId, TextChannel channel, String userId, String authorName,
            List<String> roles, String requestedId, String sourceId,String feedback) {
        return queueResume(guildId,channel,userId,authorName,roles,requestedId,sourceId,feedback,()->{});
    }

    private String queueResume(String guildId, TextChannel channel, String userId, String authorName,
            List<String> roles, String requestedId, String sourceId,String feedback,Runnable accepted) {
        String sessionId="discord_"+channel.getId(), actorKey="discord:"+userId;
        String checkpointId=requestedId.isBlank()
                ? agentEngine.latestPausedTaskId(sessionId,actorKey).orElse("") : requestedId;
        if(!DiscordTaskFlow.isTaskId(checkpointId))
            return "Нет подходящей сохранённой задачи. Используйте !resume <идентификатор задачи>.";
        final TokenQuotaManager.RunReservation reservation=quotaManager==null?null:quotaManager.reserveRun(userId,roles);
        if(reservation!=null&&!reservation.quota().allowed())
            return reservation.hasOutstandingReservation()
                    ?"Часть квоты выделена текущей задаче. Дождитесь её завершения; сохранённая задача не изменена."
                    :"Квота токенов исчерпана; сохранённое состояние не изменено. Попробуйте позже.";
        try{
        DialogueTurn turn=agentEngine.captureDialogueTurn(actorKey,sourceId);
        var submitted=taskFlow.submit(guildId,channel.getId(),userId,authorName,false,transport(channel),
                task->{
                    task.control().setTokenAllowance(reservation==null?-1:reservation.tokenAllowance());
                    return agentEngine.resumeQueryWithResult(sessionId,checkpointId,
                        "Discord @"+authorName+" (ID: "+userId+")",task.listener(),turn,task.control(),feedback);
                },result->{
                    if(quotaManager!=null)quotaManager.settleRun(reservation,result==null?0:result.totalTokens());
                },config.isTigerMode()?"🐯 Tiger":"🍃 Economy",config.getLlmModel());
        if (!submitted.admitted()) return "Agent unavailable; saved task was not consumed.";
        taskFlow.invalidateVerification(guildId,channel.getId(),userId,checkpointId);
        accepted.run();
        return "Запрос продолжения поставлен в очередь. Доступность сохранённой задачи проверит агент.";
        }catch(RuntimeException error){
            if(quotaManager!=null)quotaManager.settleRun(reservation,0);
            logger.warning("MattikAgent resume admission failed: "+error.getClass().getSimpleName());
            return "Не удалось поставить продолжение в очередь. Сохранённое состояние не изменено.";
        }
    }

    /** Main-thread queue admission after the bridge worker verified current
     * account link, and Paper rechecked the same online player's permission.
     * JDA cache-only recheck here; all original Discord quota/owner checks remain. */
    String resumeLinked(org.vaylorm.mattikagent.linked.LinkedTaskContinuity.Route route, String feedback) {
        var bridge = plugin.getLinkedContinuity();
        if (bridge == null || route == null || feedback == null || feedback.length() > 2000) return "Продолжение связанной задачи недоступно.";
        var scope = route.originalScope();
        var access = new org.vaylorm.mattikagent.linked.DiscordSrvScopeAccess(plugin::getAgentConfig);
        if (!access.allowed(scope) || !bridge.claimParked(route)) return "Связанная точка продолжения недоступна или доступ отозван.";
        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            var guild = DiscordSRV.getPlugin().getJda().getGuildById(scope.guildId());
            var channel = guild == null ? null : guild.getTextChannelById(scope.channelId());
            var member = guild == null ? null : guild.getMemberById(scope.ownerId());
            if (channel == null || member == null) return "Исходный Discord-канал или участник недоступен.";
            List<String> roles = new ArrayList<>();
            for (Role role : member.getRoles()) { roles.add(role.getId()); roles.add(role.getName()); }
            return queueResume(scope.guildId(),channel,scope.ownerId(),member.getUser().getName(),roles,
                    route.engineTaskId(),"",feedback,()->accepted.set(true));
        } finally {
            if (!accepted.get()) bridge.restoreParked(route);
        }
    }

    private String resumeVerification(DiscordTaskFlow.Verification v, TextChannel channel,String authorName,
            List<String> roles,String sourceId,String feedback){
        if(v==null)return "Эта проверка недоступна, просрочена или принадлежит другому автору.";
        String answer=queueResume(v.guild(),channel,v.owner(),authorName,roles,v.checkpoint(),sourceId,feedback);
        if(!answer.startsWith("Запрос продолжения поставлен в очередь"))taskFlow.releaseVerification(v);
        return answer;
    }

    private DiscordTaskFlow.Transport transport(TextChannel channel) {
        return new DiscordTaskFlow.Transport() {
            private final AtomicReference<Message> message = new AtomicReference<>();

            @Override
            public CompletableFuture<String> create(DiscordTaskFlow.Card card, String taskId) {
                var action = channel.sendMessageEmbeds(embed(card));
                if (!card.terminal()||!card.resumeId().isBlank()||card.detailsAvailable()) action.setActionRow(buttons(card, taskId));
                return action.allowedMentions(List.of()).submit().thenApply(m -> {
                    message.set(m);
                    return m.getId();
                });
            }

            @Override
            public CompletableFuture<Void> edit(DiscordTaskFlow.Card card, String taskId) {
                Message current = message.get();
                if (current == null) return card.terminal() ? create(card, taskId).thenApply(id -> null)
                        : CompletableFuture.completedFuture(null);
                var action = current.editMessageEmbeds(embed(card));
                if (card.terminal()&&card.resumeId().isBlank()&&!card.detailsAvailable()) action.setActionRows(List.of());
                else action.setActionRow(buttons(card, taskId));
                CompletableFuture<Void> sent = action.allowedMentions(List.of()).submit().thenApply(m -> null);
                // Only final edits get a fallback message if the original card was removed.
                return card.terminal() ? sent.exceptionallyCompose(error -> create(card, taskId).thenApply(id -> null)) : sent;
            }

            @Override
            public void overflow(List<String> parts) {
                // Keep chunks ordered, and never let model text ping roles or everyone.
                CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
                for (String part : parts) chain = chain.handle((v,e) -> null).thenCompose(v ->
                        channel.sendMessage(part).allowedMentions(List.of()).submit().thenApply(m -> null));
            }
        };
    }

    private static github.scarsz.discordsrv.dependencies.jda.api.entities.MessageEmbed embed(DiscordTaskFlow.Card card) {
        return new EmbedBuilder().setTitle(card.title()).setDescription(card.description())
                .setColor(card.color()).setFooter(card.footer()).build();
    }

    private static List<Button> buttons(DiscordTaskFlow.Card card, String taskId) {
        if(card.terminal()){
            List<Button> actions=new ArrayList<>();
            if(card.waitingVerification()){
                actions.add(Button.success(DiscordTaskFlow.component(taskId,"works"),"Всё работает"));
                actions.add(Button.primary(DiscordTaskFlow.component(taskId,"fix"),"Нужно исправить"));
            }else if(!card.resumeId().isBlank())actions.add(Button.primary(DiscordTaskFlow.component(card.resumeId(),"resume"),"Продолжить"));
            if(card.detailsAvailable())actions.add(Button.secondary(DiscordTaskFlow.component(taskId,"details"),"Подробности"));
            return actions;
        }
        List<Button> result = new ArrayList<>();
        result.add(Button.secondary(DiscordTaskFlow.component(taskId,"status"),"Статус"));
        if (!card.stopping()) {
            if (card.summarizeAvailable()) {
                result.add(Button.secondary(DiscordTaskFlow.component(taskId,"steer"),"Уточнить"));
                result.add(Button.primary(DiscordTaskFlow.component(taskId,"summary"),"Пауза с итогом"));
            }
            result.add(Button.danger(DiscordTaskFlow.component(taskId,"stop"),"Остановить"));
        }
        return result;
    }

    public void onTaskButton(ButtonClickEvent event) {
        String component = event.getComponentId();
        if (component == null || !component.startsWith(DiscordTaskFlow.PREFIX)) return;
        var guild = event.getGuild();
        var member = event.getMember();
        boolean allowed = false;
        List<String> roles = new ArrayList<>();
        String guildId = guild == null ? "" : guild.getId();
        String channelId = event.getChannel().getId();
        if (guild != null && member != null &&
                (config.getChannelIds().isEmpty() || config.getChannelIds().contains(channelId))
                && event.getChannel() instanceof TextChannel) {
            TextChannel channel = (TextChannel)event.getChannel();
            for (Role role : member.getRoles()) { roles.add(role.getId()); roles.add(role.getName()); }
            allowed = securityManager.isUserAllowed(event.getUser().getId(), roles)
                    && (config.isAllowPublicChannel() || !guild.getPublicRole().hasPermission(channel, github.scarsz.discordsrv.dependencies.jda.api.Permission.VIEW_CHANNEL));
        }
        String worksId=DiscordTaskFlow.verificationComponentId(component,"works");
        String fixId=DiscordTaskFlow.verificationComponentId(component,"fix");
        String messageId=Long.toUnsignedString(event.getMessageIdLong());
        if(worksId!=null){
            var v=taskFlow.claimWorks(worksId,guildId,channelId,messageId,event.getUser().getId(),allowed);
            String answer=v==null?"Эта проверка недоступна или принадлежит другому автору.":
                    resumeVerification(v,(TextChannel)event.getChannel(),event.getUser().getName(),roles,messageId,DiscordTaskFlow.WORKS_FEEDBACK);
            event.reply(answer).setEphemeral(true).queue();
            return;
        }
        if(fixId!=null){
            var v=taskFlow.openVerificationInput(fixId,guildId,channelId,messageId,event.getUser().getId(),allowed);
            if(v==null){event.reply("Эта проверка недоступна или принадлежит другому автору.").setEphemeral(true).queue();return;}
            // The shaded JDA 4 in DiscordSRV 1.30.5 does not implement modal interactions.
            // An explicit reply to the original message preserves the exact card scope.
            event.reply("Ответьте (Reply) на **исходную карточку задачи** обычным сообщением: опишите, что не работает. Команда не нужна. "
                    +"До "+DiscordTaskFlow.MAX_FIX_CHARS+" символов, в течение 10 минут. Уточнение сможет отправить только автор задачи.")
                    .setEphemeral(true).queue();
            return;
        }
        String checkpointId=DiscordTaskFlow.resumeComponentId(component);
        if(checkpointId!=null){
            String answer=!allowed?"Задача недоступна или принадлежит другому автору.":
                    queueResume(guildId,(TextChannel)event.getChannel(),event.getUser().getId(),
                            event.getUser().getName(),roles,checkpointId,Long.toUnsignedString(event.getMessageIdLong()),"");
            event.reply(answer).setEphemeral(true).queue();
            return;
        }
        String reply = taskFlow.click(component, guildId, channelId, Long.toUnsignedString(event.getMessageIdLong()),
                event.getUser().getId(), allowed);
        if (reply != null) event.reply(reply).setEphemeral(true).queue();
    }
}
