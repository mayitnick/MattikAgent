package org.vaylorm.mattikagent.discord;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.api.Subscribe;
import github.scarsz.discordsrv.api.events.DiscordGuildMessageReceivedEvent;
import github.scarsz.discordsrv.api.events.DiscordReadyEvent;
import github.scarsz.discordsrv.dependencies.jda.api.EmbedBuilder;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Member;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Message;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Role;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import github.scarsz.discordsrv.dependencies.jda.api.entities.User;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.agent.ActionStep;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.agent.DialogueTurn;
import org.vaylorm.mattikagent.agent.AgentProgressListener;
import org.vaylorm.mattikagent.agent.QueryResult;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.discord.publish.DiscordPublish;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, CompletableFuture<Void>> channelPipelines = new ConcurrentHashMap<>();
    private boolean subscribed = false;
    private final DiscordPublish publishing;

    public DiscordSRVGateway(MattikAgentPlugin plugin, AgentEngine agentEngine, AgentConfig config, SecurityManager securityManager, TokenQuotaManager quotaManager, Logger logger) {
        this.plugin = plugin;
        this.agentEngine = agentEngine;
        this.config = config;
        this.securityManager = securityManager;
        this.quotaManager = quotaManager;
        this.logger = logger;
        this.attachmentReview = new AttachmentReview(config, logger);
        this.publishing = new DiscordPublish(plugin, securityManager, quotaManager);
    }

    @Override
    public void start() {
        try {
            DiscordSRV.api.subscribe(this);
            subscribed = true;
            logger.info("✔ [DiscordSRVGateway] Успешно подключен к DiscordSRV API!");
            if (DiscordSRV.isReady && DiscordSRV.getPlugin().getJda() != null) {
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
        publishing.close();
        attachmentReview.stopAll();
        heartbeatScheduler.shutdownNow();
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
        if (publishing.handle(event, content)) return;

        // 1. Проверка системных команд
        if (content.equalsIgnoreCase("!compact")) {
            String sessionId = "discord_" + channelId;
            channel.sendTyping().queue();
            String res = agentEngine.compactSession(sessionId);
            channel.sendMessage("🗜️ **Сжатие контекста:** " + res).queue();
            return;
        }

        if (content.equalsIgnoreCase("!stop") || content.equalsIgnoreCase("!cancel")) {
            String sessionId = "discord_" + channelId;
            if (attachmentReview.stop(sessionId)) {
                channel.sendMessage("⏹️ Останавливаю разбор вложений.").queue();
                return;
            }
            agentEngine.cancelTask(sessionId);
            channel.sendMessage("⏹️ **Сигнал экстренной остановки отправлен агенту.** Текущая задача немедленно прерывается...").queue();
            return;
        }

        if (content.equalsIgnoreCase("!softstop") || content.equalsIgnoreCase("!pause") || content.equalsIgnoreCase("!wrapup")) {
            String sessionId = "discord_" + channelId;
            if (attachmentReview.stop(sessionId)) {
                channel.sendMessage("⏹️ Останавливаю разбор вложений. Серверные действия не запускались.").queue();
                return;
            }
            agentEngine.requestSoftStop(sessionId);
            channel.sendMessage("🛑 **Сигнал мягкого останова отправлен агенту.** Агент завершает шаги и формирует подробный отчёт с вопросами...").queue();
            return;
        }

        if (content.equalsIgnoreCase("!clear")) {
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
        if (quotaManager != null) {
            TokenQuotaManager.QuotaCheckResult quota = quotaManager.checkQuota(userId, userRoles);
            if (!quota.allowed()) {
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
            // Резервируем типичный ожидаемый объём, чтобы параллельные запросы не обходили лимит
            quotaManager.reserve(userId, 5000L);
        }

        channel.sendTyping().queue();

        String authorName = author.getName();
        String authorContext = "DiscordSRV @" + authorName + " (ID: " + userId + ")";
        logger.info("[DiscordSRVGateway] Запрос от " + authorContext + ": " + content);

        String sessionId = "discord_" + channelId;

        DialogueTurn turn = agentEngine.captureDialogueTurn("discord:" + userId, event.getMessage().getId());
        List<AttachmentReview.File> attachments = event.getMessage().getAttachments().stream()
                .map(file -> new AttachmentReview.File(file.getFileName(), file.getUrl(), file.getSize()))
                .toList();

        // Очередь задач на уровне канала для исключения состояния гонки
        channelPipelines.compute(channelId, (k, currentChain) -> {
            CompletableFuture<Void> previous = (currentChain == null || currentChain.isDone())
                    ? CompletableFuture.completedFuture(null)
                    : currentChain;

            return previous.thenComposeAsync(v -> {
                CompletableFuture<Void> stepFut = new CompletableFuture<>();
                executeAgentQuery(channel, content, authorContext, sessionId, authorName, userId, userRoles, stepFut, turn, attachments);
                return stepFut;
            }).exceptionally(ex -> {
                plugin.getLogger().severe("[DiscordSRVGateway] Необработанная ошибка в очереди задач: " + ex.getMessage());
                return null;
            });
        });
    }

    private void executeAgentQuery(TextChannel channel, String content, String authorContext, String sessionId,
                                   String authorName, String userId, List<String> userRoles, CompletableFuture<Void> stepFut, DialogueTurn turn, List<AttachmentReview.File> attachments) {
        // Отправляем стартовое сообщение
        EmbedBuilder initEmbed = new EmbedBuilder();
        initEmbed.setTitle("⚡ Mattik AI Agent • Выполнение задачи...");
        initEmbed.setColor(new Color(59, 130, 246));
        initEmbed.setDescription("🔍 *Анализирую запрос и планирую действия...*");
        initEmbed.setFooter("Запрос от @" + authorName + " • В процессе...", null);

        channel.sendMessageEmbeds(initEmbed.build()).queue(progressMsg -> {
            AtomicLong lastEditTime = new AtomicLong(0);
            AtomicReference<String> latestStatus = new AtomicReference<>("Планирую действия...");
            AtomicInteger latestStepsCount = new AtomicInteger(0);
            long queryStartTime = System.currentTimeMillis();
            AtomicLong lastBroadcast = new AtomicLong(queryStartTime);
            AtomicReference<Message> heartbeatMsg = new AtomicReference<>(null);

            ScheduledFuture<?> heartbeatTask = heartbeatScheduler.scheduleAtFixedRate(() -> {
                try {
                    long elapsed = System.currentTimeMillis() - queryStartTime;
                    if (elapsed >= 120_000 && (System.currentTimeMillis() - lastBroadcast.get() >= 60_000)) {
                        lastBroadcast.set(System.currentTimeMillis());
                        long minutes = elapsed / 60_000;
                        long seconds = (elapsed % 60_000) / 1000;
                        String timeStr = minutes + " мин " + seconds + " сек";

                        String text = "⏳ **Фоновый статус:** Агент выполняет задачу уже **" + timeStr + "**.\n" +
                                "• Выполнено шагов: **" + latestStepsCount.get() + "**\n" +
                                "• Текущее действие: *" + latestStatus.get() + "*";

                        Message cur = heartbeatMsg.get();
                        if (cur == null) {
                            channel.sendMessage(text).queue(heartbeatMsg::set);
                        } else {
                            cur.editMessage(text).queue(null, err -> channel.sendMessage(text).queue(heartbeatMsg::set));
                        }
                    }
                } catch (Exception ignored) {}
            }, 15, 15, TimeUnit.SECONDS);

            AgentProgressListener progressListener = (status, steps) -> {
                channel.sendTyping().queue();
                latestStatus.set(status);
                latestStepsCount.set(steps.size());

                long now = System.currentTimeMillis();
                if (now - lastEditTime.get() >= 1200) {
                    lastEditTime.set(now);
                    try {
                        EmbedBuilder updateEmbed = new EmbedBuilder();
                        updateEmbed.setTitle("⚡ Mattik AI Agent • Выполнение задачи...");
                        updateEmbed.setColor(new Color(59, 130, 246));

                        StringBuilder sb = new StringBuilder();
                        sb.append("🔍 *").append(status).append("*\n\n");
                        if (!steps.isEmpty()) {
                            int total = steps.size();
                            int maxVisible = 10;
                            int startIndex = Math.max(0, total - maxVisible);

                            sb.append("**Выполненные шаги (всего: ").append(total).append("):**\n");
                            if (startIndex > 0) {
                                sb.append("*(ранее выполнено шагов: ").append(startIndex).append(")*\n");
                            }
                            for (int i = startIndex; i < total; i++) {
                                sb.append("• ").append(steps.get(i).toMarkdown()).append("\n");
                            }
                        }

                        String desc = sb.toString();
                        if (desc.length() > 3900) {
                            desc = desc.substring(0, 3900) + "...";
                        }
                        updateEmbed.setDescription(desc);
                        updateEmbed.setFooter("Запрос от @" + authorName + " • Шагов: " + steps.size(), null);
                        progressMsg.editMessageEmbeds(updateEmbed.build()).queue(null, err -> {});
                    } catch (Exception ignored) {}
                }
            };

            runQuery(sessionId, content, authorContext, progressListener, turn, attachments)
                    .whenComplete((res, throwable) -> {
                        heartbeatTask.cancel(false);
                        stepFut.complete(null);
                        try {
                            if (quotaManager != null) {
                                quotaManager.releaseReservation(userId, 5000L);
                            }
                            if (throwable != null) {
                                plugin.getLogger().severe("[DiscordSRVGateway] Ошибка выполнения задачи: " + throwable.getMessage());
                                channel.sendMessage("❌ **Произошла ошибка при выполнении задачи:** " + throwable.getMessage()).queue();
                                return;
                            }
                            if (quotaManager != null) {
                                quotaManager.recordUsage(userId, res.totalTokens());
                            }
                            sendFinalResponse(channel, progressMsg, heartbeatMsg.get(), res, authorName, userId, userRoles);
                        } catch (Exception e) {
                            plugin.getLogger().severe("[DiscordSRVGateway] Сбой при финализации ответа: " + e.getMessage());
                        }
                    });
        }, failure -> {
            runQuery(sessionId, content, authorContext, null, turn, attachments)
                    .whenComplete((res, throwable) -> {
                        stepFut.complete(null);
                        try {
                            if (quotaManager != null) {
                                quotaManager.releaseReservation(userId, 5000L);
                            }
                            if (throwable != null) {
                                plugin.getLogger().severe("[DiscordSRVGateway] Ошибка выполнения задачи: " + throwable.getMessage());
                                channel.sendMessage("❌ **Произошла ошибка при выполнении задачи:** " + throwable.getMessage()).queue();
                                return;
                            }
                            if (quotaManager != null) {
                                quotaManager.recordUsage(userId, res.totalTokens());
                            }
                            sendFinalResponse(channel, null, null, res, authorName, userId, userRoles);
                        } catch (Exception e) {
                            plugin.getLogger().severe("[DiscordSRVGateway] Сбой при финализации ответа: " + e.getMessage());
                        }
                    });
        });
    }

    private CompletableFuture<QueryResult> runQuery(String sessionId, String content, String authorContext,
            AgentProgressListener listener, DialogueTurn turn, List<AttachmentReview.File> attachments) {
        if (attachments.isEmpty()) {
            return agentEngine.processQueryWithResult(sessionId, content, authorContext, listener, turn);
        }
        if (listener != null) listener.onProgress("Читаю вложения...", List.of());
        return attachmentReview.submit(sessionId, content, attachments);
    }

    private void sendFinalResponse(TextChannel channel, Message progressMsg, Message heartbeatMsg, QueryResult result, String authorName, String userId, List<String> userRoles) {
        if (heartbeatMsg != null) {
            heartbeatMsg.delete().queue(null, err -> {});
        }

        String text = result.content();

        if (userId != null && !userId.isBlank()) {
            boolean isError = text.startsWith("❌ **Ошибка") || text.startsWith("❌ Ошибка");
            boolean isStopped = text.contains("⏹️ **Выполнение задачи остановлено") || text.contains("🛑 **Мягкий останов");
            if (isError) {
                channel.sendMessage("<@" + userId + ">, произошла ошибка при выполнении ⚠️").queue();
            } else if (isStopped) {
                channel.sendMessage("<@" + userId + ">, задача остановлена ⏹️").queue();
            } else {
                channel.sendMessage("<@" + userId + ">, готово! ✅").queue();
            }
        }
        List<ActionStep> steps = result.steps();
        double seconds = result.durationMs() / 1000.0;

        EmbedBuilder embed = new EmbedBuilder();
        embed.setTitle("💬 Ответ Mattik AI Agent");
        embed.setColor(new Color(245, 158, 11)); // Янтарный

        StringBuilder body = new StringBuilder();
        if (steps != null && !steps.isEmpty()) {
            int total = steps.size();
            int maxVisible = 12;
            int startIndex = Math.max(0, total - maxVisible);
            body.append("**📋 Лог выполненных действий (всего шагов: ").append(total).append("):**\n");
            if (startIndex > 0) {
                body.append("*(ранее выполнено шагов: ").append(startIndex).append(")*\n");
            }
            for (int i = startIndex; i < total; i++) {
                body.append("• ").append(steps.get(i).toMarkdown()).append("\n");
            }
            body.append("\n**💬 Результат:**\n");
        }
        body.append(text);

        String fullDescription = body.toString();
        long totalTokens = result.totalTokens();
        String tokensStr = totalTokens > 1000 ? String.format("%.1fk", totalTokens / 1000.0) : String.valueOf(totalTokens);

        String quotaFooter = "";
        if (quotaManager != null) {
            String qStr = quotaManager.formatQuotaFooter(userId, userRoles);
            if (qStr != null) {
                quotaFooter = " • Квота: " + qStr;
            }
        }

        String modeBadge = config.isTigerMode() ? "🐯 Tiger" : "🍃 Economy";
        embed.setFooter(String.format("%s • @%s • Время: %.1fс • Шагов: %d • Токенов: ~%s (%s)%s",
                modeBadge, authorName, seconds, steps != null ? steps.size() : 0, tokensStr, config.getLlmModel(), quotaFooter), null);

        if (fullDescription.length() <= 3900) {
            embed.setDescription(fullDescription);
            if (progressMsg != null) {
                progressMsg.editMessageEmbeds(embed.build()).queue(null, err -> channel.sendMessageEmbeds(embed.build()).queue());
            } else {
                channel.sendMessageEmbeds(embed.build()).queue();
            }
        } else {
            int totalSteps = steps != null ? steps.size() : 0;
            String headerOnly = (steps != null && !steps.isEmpty())
                    ? "**📋 Лог выполненных действий (всего шагов: " + totalSteps + "):**\n*(шаги опущены для экономии места)*\n\n**💬 Результат:**\n"
                    : "";
            int sliceLen = Math.min(text.length(), Math.max(1000, 3800 - headerOnly.length()));
            embed.setDescription(headerOnly + text.substring(0, sliceLen));
            if (progressMsg != null) {
                progressMsg.editMessageEmbeds(embed.build()).queue(null, err -> channel.sendMessageEmbeds(embed.build()).queue());
            } else {
                channel.sendMessageEmbeds(embed.build()).queue();
            }

            // Отправляем остаток текста отдельными сообщениями (до 1950 символов), чтобы длинные отчеты никогда не обрывались
            String remaining = text.substring(sliceLen);
            while (!remaining.isBlank()) {
                int chunk = Math.min(remaining.length(), 1950);
                String part = remaining.substring(0, chunk);
                remaining = remaining.substring(chunk);
                channel.sendMessage(part).queue();
            }
        }
    }
}
