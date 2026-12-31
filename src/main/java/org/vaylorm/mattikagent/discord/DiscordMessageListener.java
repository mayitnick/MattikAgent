package org.vaylorm.mattikagent.discord;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.agent.DialogueTurn;
import org.vaylorm.mattikagent.agent.QueryResult;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Слушатель входящих сообщений Discord для Standalone JDA.
 */
public class DiscordMessageListener extends ListenerAdapter {

    private final AgentEngine agentEngine;
    private final AttachmentReview attachmentReview;
    private final AgentConfig config;
    private final SecurityManager securityManager;
    private final TokenQuotaManager quotaManager;
    private final Logger logger;
    private final DiscordTaskFlow taskFlow = new DiscordTaskFlow();

    public void shutdown() {
        attachmentReview.stopAll();
        taskFlow.close();
    }

    public DiscordMessageListener(AgentEngine agentEngine, AgentConfig config, SecurityManager securityManager, TokenQuotaManager quotaManager, Logger logger) {
        this.agentEngine = agentEngine;
        this.config = config;
        this.securityManager = securityManager;
        this.quotaManager = quotaManager;
        this.logger = logger;
        this.attachmentReview = new AttachmentReview(config, logger);
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (event.getAuthor().isBot()) return;
        if (!event.isFromGuild()) return;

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

        TextChannel channel = event.getChannel().asTextChannel();

        if (!config.isAllowPublicChannel() && event.getGuild().getPublicRole().hasPermission(channel, net.dv8tion.jda.api.Permission.VIEW_CHANNEL)) {
            channel.sendMessage("⚠️ **Защита безопасности MattikAgent:** Канал <#" + channelId + "> доступен роли `@everyone`!\n" +
                    "Агент обладает доступом к консоли сервера и отключен от публичных каналов для защиты от несанкционированного доступа.\n" +
                    "🔒 *Сделайте этот канал приватным (только для Администраторов) или укажите `allow_public_channel: true` в `plugins/MattikAgent/config.yml`.*").queue();
            return;
        }

        String content = event.getMessage().getContentRaw().trim();
        boolean hasAttachments = !event.getMessage().getAttachments().isEmpty();
        if (content.isEmpty() && !hasAttachments) return;
        if (content.matches("(?is)^!publish(?:\\s.*)?$")) {
            channel.sendMessage("Публикации MattikAgent доступны только через DiscordSRV.").queue();
            return;
        }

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
            channel.sendMessage(answer).setAllowedMentions(List.of()).queue();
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
            channel.sendMessage(reply).setAllowedMentions(List.of()).queue();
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
                limitEb.setColor(new Color(239, 68, 68));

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
        String authorContext = "Discord @" + authorName + " (ID: " + userId + ")";
        logger.info("[DiscordMessageListener] Task accepted from "+userId+" in channel "+channelId);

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
        if (!submitted.admitted()) return "Агент недоступен; сохранённое состояние не изменено.";
        taskFlow.invalidateVerification(guildId,channel.getId(),userId,checkpointId);
        return "Запрос продолжения поставлен в очередь. Доступность сохранённой задачи проверит агент.";
        }catch(RuntimeException error){
            if(quotaManager!=null)quotaManager.settleRun(reservation,0);
            logger.warning("MattikAgent resume admission failed: "+error.getClass().getSimpleName());
            return "Не удалось поставить продолжение в очередь. Сохранённое состояние не изменено.";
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
                return action.setAllowedMentions(List.of()).submit().thenApply(m -> {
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
                if (card.terminal()&&card.resumeId().isBlank()&&!card.detailsAvailable()) action.setComponents(List.of());
                else action.setActionRow(buttons(card, taskId));
                CompletableFuture<Void> sent = action.setAllowedMentions(List.of()).submit().thenApply(m -> null);
                // Only final edits get a fallback message if the original card was removed.
                return card.terminal() ? sent.exceptionallyCompose(error -> create(card, taskId).thenApply(id -> null)) : sent;
            }

            @Override
            public void overflow(List<String> parts) {
                // Keep chunks ordered, and never let model text ping roles or everyone.
                CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
                for (String part : parts) chain = chain.handle((v,e) -> null).thenCompose(v ->
                        channel.sendMessage(part).setAllowedMentions(List.of()).submit().thenApply(m -> null));
            }
        };
    }

    private static net.dv8tion.jda.api.entities.MessageEmbed embed(DiscordTaskFlow.Card card) {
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

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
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
                && event.getChannel().getType() == net.dv8tion.jda.api.entities.channel.ChannelType.TEXT) {
            TextChannel channel = event.getChannel().asTextChannel();
            for (Role role : member.getRoles()) { roles.add(role.getId()); roles.add(role.getName()); }
            allowed = securityManager.isUserAllowed(event.getUser().getId(), roles)
                    && (config.isAllowPublicChannel() || !guild.getPublicRole().hasPermission(channel, net.dv8tion.jda.api.Permission.VIEW_CHANNEL));
        }
        String worksId=DiscordTaskFlow.verificationComponentId(component,"works");
        String fixId=DiscordTaskFlow.verificationComponentId(component,"fix");
        String messageId=Long.toUnsignedString(event.getMessageIdLong());
        if(worksId!=null){
            var v=taskFlow.claimWorks(worksId,guildId,channelId,messageId,event.getUser().getId(),allowed);
            String answer=v==null?"Эта проверка недоступна или принадлежит другому автору.":
                    resumeVerification(v,event.getChannel().asTextChannel(),event.getUser().getName(),roles,messageId,DiscordTaskFlow.WORKS_FEEDBACK);
            event.reply(answer).setEphemeral(true).queue();
            return;
        }
        if(fixId!=null){
            var v=taskFlow.openVerificationInput(fixId,guildId,channelId,messageId,event.getUser().getId(),allowed);
            if(v==null){event.reply("Эта проверка недоступна или принадлежит другому автору.").setEphemeral(true).queue();return;}
            var input=net.dv8tion.jda.api.interactions.components.text.TextInput.create(
                    "feedback","Что именно не работает?",net.dv8tion.jda.api.interactions.components.text.TextInputStyle.PARAGRAPH)
                    .setRequiredRange(1,DiscordTaskFlow.MAX_FIX_CHARS)
                    .setPlaceholder("Что сделали, что ожидали и что получилось?").build();
            var modal=net.dv8tion.jda.api.interactions.modals.Modal.create(
                    DiscordTaskFlow.component(fixId,"fix-input"),"Нужно исправить")
                    .addActionRow(input).build();
            event.replyModal(modal).queue();
            return;
        }
        String checkpointId=DiscordTaskFlow.resumeComponentId(component);
        if(checkpointId!=null){
            String answer=!allowed?"Задача недоступна или принадлежит другому автору.":
                    queueResume(guildId,event.getChannel().asTextChannel(),event.getUser().getId(),
                            event.getUser().getName(),roles,checkpointId,Long.toUnsignedString(event.getMessageIdLong()),"");
            event.reply(answer).setEphemeral(true).queue();
            return;
        }
        String reply = taskFlow.click(component, guildId, channelId, Long.toUnsignedString(event.getMessageIdLong()),
                event.getUser().getId(), allowed);
        if (reply != null) event.reply(reply).setEphemeral(true).queue();
    }
    @Override
    public void onModalInteraction(net.dv8tion.jda.api.events.interaction.ModalInteractionEvent event) {
        String cardId=DiscordTaskFlow.verificationComponentId(event.getModalId(),"fix-input");
        if(cardId==null)return;
        var guild=event.getGuild();
        var member=event.getMember();
        String guildId=guild==null?"":guild.getId(),channelId=event.getChannel().getId();
        boolean allowed=false;
        List<String> roles=new ArrayList<>();
        if(guild!=null && member!=null && (config.getChannelIds().isEmpty()||config.getChannelIds().contains(channelId))
                && event.getChannel().getType()==net.dv8tion.jda.api.entities.channel.ChannelType.TEXT){
            TextChannel channel=event.getChannel().asTextChannel();
            for(Role role:member.getRoles()){roles.add(role.getId());roles.add(role.getName());}
            allowed=securityManager.isUserAllowed(event.getUser().getId(),roles)
                    &&(config.isAllowPublicChannel()||!guild.getPublicRole().hasPermission(channel,net.dv8tion.jda.api.Permission.VIEW_CHANNEL));
        }
        var input=event.getValue("feedback");
        String feedback=input==null?"":input.getAsString();
        String messageId=event.getMessage()==null?null:event.getMessage().getId();
        var v=taskFlow.claimFix(cardId,guildId,channelId,messageId,event.getUser().getId(),allowed,feedback);
        String answer=v==null?"Проверка недоступна или уточнение пустое/слишком длинное. Откройте карточку повторно.":
                resumeVerification(v,event.getChannel().asTextChannel(),event.getUser().getName(),roles,event.getId(),
                        DiscordTaskFlow.fixFeedback(feedback));
        event.reply(answer).setEphemeral(true).queue();
    }
}
