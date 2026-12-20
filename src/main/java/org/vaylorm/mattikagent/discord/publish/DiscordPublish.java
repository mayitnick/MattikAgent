package org.vaylorm.mattikagent.discord.publish;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import github.scarsz.discordsrv.api.events.DiscordGuildMessageReceivedEvent;
import github.scarsz.discordsrv.dependencies.jda.api.Permission;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Guild;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Member;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import github.scarsz.discordsrv.dependencies.jda.api.utils.data.DataObject;
import github.scarsz.discordsrv.dependencies.jda.internal.requests.RestActionImpl;
import github.scarsz.discordsrv.dependencies.jda.internal.requests.Route;
import github.scarsz.discordsrv.dependencies.jda.internal.utils.PermissionUtil;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Privileged publishing runs beside, never inside, the general tool-enabled agent. */
public final class DiscordPublish implements AutoCloseable {
    private static final long SEND_POLLS = 1L << 49;
    private static final long RESERVED_TOKENS = 5000;
    private static final String SYSTEM = """
            Compose a Discord message based only on the operator request. Call the discord_api function exactly once with the draft data.
            Allowed top-level keys: content, embeds, poll; omit unused keys. Do not include channel or message IDs,
            credentials, URLs as embed properties, mentions, attachments, commands, or extra fields.
            content: plain string (up to 2000 characters).
            embeds: up to 3 objects, with optional title, description, color (integer), fields
              (array of {name, value, inline}), footer ({text}). Total embed text <=6000 characters.
            poll: {question: {text}, answers: [{poll_media: {text}}, ...], duration: 24, allow_multiselect: false}.
            For a poll use 2–10 distinct answers, question up to 300 characters, answers up to 55,
            duration 1–168 hours. Do not combine poll and embeds.
            Match the operator's language unless they ask otherwise. Never claim anything was sent.
            """;

    private static final String TOOL = """
            {"type":"function","function":{"name":"discord_api","description":"Prepare one message, embed or poll as specified. Does not publish or approve.","parameters":{"type":"object","additionalProperties":false,"properties":{"content":{"type":"string","maxLength":2000},"embeds":{"type":"array","items":{"type":"object"},"maxItems":3},"poll":{"type":"object"}}}}}
            """;

    private final MattikAgentPlugin plugin;
    private final SecurityManager security;
    private final TokenQuotaManager quota;
    private final PublishApprovals approvals = new PublishApprovals(Clock.systemUTC());
    private final Set<String> composing = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), r -> {
                Thread thread = new Thread(r, "Mattik-Discord-Publish");
                thread.setDaemon(true);
                return thread;
            });
    private volatile boolean closed;

    public DiscordPublish(MattikAgentPlugin plugin, SecurityManager security, TokenQuotaManager quota) {
        this.plugin = plugin;
        this.security = security;
        this.quota = quota;
    }

    /** Return true for a consumed feature command even when disabled; never fall through to the tool agent. */
    public boolean handle(DiscordGuildMessageReceivedEvent event, String text) {
        AgentConfig config = plugin.getAgentConfig();
        boolean command = text.strip().matches("(?is)^!publish(?:\\s.*)?$");
        if (!command && !config.isDiscordPublishEnabled()) return false;
        PublishInput input = PublishInput.parse(text);
        if (input == null) return false;
        var origin = new PublishApprovals.Origin(event.getGuild().getId(), event.getChannel().getId(), event.getAuthor().getId());
        Guild guild = event.getGuild();
        TextChannel channel = event.getChannel();
        if (closed || event.getAuthor().isBot() || event.getMessage().isWebhookMessage() || !originAllowed(guild, origin, config)) {
            return true;
        }

        if (input.mode() == PublishInput.Mode.INVALID) {
            notice(channel, "Использование: !publish #канал <что написать> (канал выбери через упоминание).");
            return true;
        }
        if (input.mode() == PublishInput.Mode.APPROVE || input.mode() == PublishInput.Mode.DENY) {
            var draft = approvals.consume(input.value(), origin, config);
            if (draft == null) {
                notice(channel, "Черновик недоступен: проверь код, автора, канал и срок.");
            } else if (input.mode() == PublishInput.Mode.DENY) {
                notice(channel, "Черновик отменён. Ничего не отправлено.");
            } else {
                try {
                    send(guild, channel, draft);
                } catch (RuntimeException error) {
                    notice(channel, "Не удалось поставить публикацию в очередь Discord. Проверь канал перед повторной попыткой.");
                }
            }
            return true;
        }

        String destination = input.value() == null ? origin.channel() : input.value();
        boolean direct = input.mode() == PublishInput.Mode.DIRECT && destination.equals(origin.channel());
        if (input.mode() == PublishInput.Mode.DIRECT && !direct) {
            notice(channel, "Публикация в другой канал требует предварительного просмотра черновика.");
        }
        String reply = null;
        var reference = event.getMessage().getMessageReference();
        if (reference != null) {
            if (!destination.equals(reference.getChannelId()) || !origin.guild().equals(reference.getGuildId()) ||
                    !PublishPayload.id(reference.getMessageId())) {
                notice(channel, "Ответ можно отправить только в тот канал, в котором находится исходное сообщение.");
                return true;
            }
            reply = reference.getMessageId();
        }
        if (!destinationAllowed(guild, origin.user(), destination, config, false, false, reply != null)) {
            notice(channel, "Этот канал не разрешён для публикации или не хватает прав у тебя либо бота.");
            return true;
        }
        String userKey = origin.guild() + ":" + origin.user();
        if (!composing.add(userKey)) {
            notice(channel, "Твой предыдущий черновик ещё готовится.");
            return true;
        }
        if (quota != null && !quota.checkQuota(origin.user(), roles(event.getMember())).allowed()) {
            composing.remove(userKey);
            notice(channel, "Квота модели исчерпана.");
            return true;
        }
        if (quota != null) quota.reserve(origin.user(), RESERVED_TOKENS);
        String replyId = reply;
        try {
            executor.execute(() -> {
                try {
                    prepare(guild, channel, origin, destination, input.instruction(), replyId, config, direct);
                } finally {
                    composing.remove(userKey);
                    if (quota != null) quota.releaseReservation(origin.user(), RESERVED_TOKENS);
                }
            });
        } catch (RejectedExecutionException error) {
            composing.remove(userKey);
            if (quota != null) quota.releaseReservation(origin.user(), RESERVED_TOKENS);
            if (!closed) notice(channel, "Очередь черновиков занята. Попробуй позже.");
        }
        return true;
    }

    private void prepare(Guild guild, TextChannel channel, PublishApprovals.Origin origin, String destination,
                         String instruction, String reply, AgentConfig config, boolean direct) {
        if (!samePolicy(config) || !originAllowed(guild, origin, config) ||
                !destinationAllowed(guild, origin.user(), destination, config, false, false, reply != null)) return;
        try {
            String raw;
            if (instruction.stripLeading().startsWith("{")) {
                raw = instruction; // Explicit operator JSON is validated identically and never invokes the agent.
            } else {
                var messages = new JsonArray();
                messages.add(message("system", SYSTEM));
                messages.add(message("user", instruction));
                var tools = new JsonArray();
                tools.add(JsonParser.parseString(TOOL));
                var response = new LLMClient(config, plugin.getLogger()).chat(messages, tools, "required");
                if (quota != null) quota.recordUsage(origin.user(), response.getPromptTokens() + response.getCompletionTokens());
                var calls = response.getToolCalls();
                if (calls.size() != 1 || !calls.getFirst().name().equals("discord_api")) {
                    throw new IllegalArgumentException("Expected one discord_api call");
                }
                raw = calls.getFirst().argumentsJson();
            }
            String normalized = PublishPayload.normalize(raw, destination, reply);
            JsonObject json = JsonParser.parseString(normalized).getAsJsonObject();
            if (!samePolicy(config) || !originAllowed(guild, origin, config)) return;
            if (!destinationAllowed(guild, origin.user(), destination, config,
                    json.has("poll"), json.has("embeds"), reply != null)) {
                notice(channel, "Не хватает прав для такого сообщения, опроса или ответа. Ничего не отправлено.");
                return;
            }
            String token = approvals.stage(origin, destination, normalized, config);
            if (token == null) {
                notice(channel, "Сначала подтверди или отмени предыдущий черновик либо дождись его истечения.");
                return;
            }
            if (direct) {
                approvals.ready(token);
                var draft = approvals.consume(token, origin, config);
                if (draft != null) send(guild, channel, draft);
                return;
            }
            channel.sendMessage("Черновик для <#" + destination + ">. В файле точное содержимое запроса к Discord. "
                            + "Проверь его перед отправкой, особенно если переносишь текст в другой канал.\n"
                            + "Отправить: `!publish approve " + token + "`\n"
                            + "Отменить: `!publish deny " + token + "` · действует 5 минут.")
                    .allowedMentions(List.of()).mentionRepliedUser(false)
                    .addFile(normalized.getBytes(StandardCharsets.UTF_8), "mattik-draft.json")
                    .setCheck(() -> samePolicy(config) && originAllowed(guild, origin, config))
                    .queue(ok -> approvals.ready(token), error -> approvals.discard(token));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            if (samePolicy(config) && originAllowed(guild, origin, config)) {
                notice(channel, "Не удалось подготовить корректный черновик. Ничего не отправлено.");
            }
        }
    }

    private void send(Guild guild, TextChannel originChannel, PublishApprovals.Draft draft) {
        if (!sendAllowed(guild, draft)) {
            notice(originChannel, "Публикация отменена: изменились права, конфигурация или срок. Создай новый черновик.");
            return;
        }
        // Fixed Discord route. DiscordSRV/JDA own authentication, HTTP transport and rate limiting.
        // Neither the operator draft nor the model can provide an HTTP method, route, header or token.
        var request = new RestActionImpl<String>(guild.getJDA(), messageRoute(draft.destination()),
                DataObject.fromJson(draft.json()), (response, ignored) -> response.getObject().getString("id"));
        request.setCheck(() -> sendAllowed(guild, draft)).deadline(draft.expiresAt()).queue(
                id -> {
                    if (PublishPayload.id(id) && originAllowed(guild, draft.origin(), plugin.getAgentConfig())) {
                        notice(originChannel, "Сообщение опубликовано: https://discord.com/channels/" + guild.getId()
                                + "/" + draft.destination() + "/" + id);
                    }
                }, error -> {
                    if (originAllowed(guild, draft.origin(), plugin.getAgentConfig())) {
                        notice(originChannel, "Discord не подтвердил публикацию. Проверь канал перед повторной попыткой.");
                    }
                });
    }

    static Route.CompiledRoute messageRoute(String destination) {
        if (!PublishPayload.id(destination)) throw new IllegalArgumentException("Invalid destination");
        return Route.Messages.SEND_MESSAGE.compile(destination);
    }

    private boolean sendAllowed(Guild guild, PublishApprovals.Draft draft) {
        AgentConfig config = plugin.getAgentConfig();
        if (!approvals.valid(draft, config) || !originAllowed(guild, draft.origin(), config)) return false;
        JsonObject payload = JsonParser.parseString(draft.json()).getAsJsonObject();
        return destinationAllowed(guild, draft.origin().user(), draft.destination(), config,
                payload.has("poll"), payload.has("embeds"), payload.has("message_reference"));
    }

    private boolean samePolicy(AgentConfig config) { return !closed && plugin.getAgentConfig() == config; }

    private boolean originAllowed(Guild guild, PublishApprovals.Origin origin, AgentConfig config) {
        if (!samePolicy(config) || !config.isDiscordEnabled() || !config.isDiscordPublishEnabled()
                || !guild.getId().equals(origin.guild()) || !config.getChannelIds().contains(origin.channel())) return false;
        TextChannel channel = guild.getTextChannelById(origin.channel());
        Member operator = guild.getMemberById(origin.user());
        return channel != null && operator != null && !guild.getPublicRole().hasPermission(channel, Permission.VIEW_CHANNEL)
                && security.isUserAllowed(origin.user(), roles(operator))
                && operator.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE)
                && guild.getSelfMember().hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE);
    }

    private static boolean destinationAllowed(Guild guild, String user, String destination, AgentConfig config,
                                              boolean poll, boolean embeds, boolean reply) {
        if (!PublishPayload.id(destination) || !config.getDiscordPublishDestinations().contains(destination)) return false;
        TextChannel channel = guild.getTextChannelById(destination); // No other guilds or DMs.
        Member operator = guild.getMemberById(user);
        Member bot = guild.getSelfMember();
        return canPublish(operator, channel, poll, embeds, reply) && canPublish(bot, channel, poll, embeds, reply);
    }

    static boolean canPublish(Member member, TextChannel channel, boolean poll, boolean embeds, boolean reply) {
        return member != null && channel != null && member.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE)
                && (!embeds || member.hasPermission(channel, Permission.MESSAGE_EMBED_LINKS))
                && (!reply || member.hasPermission(channel, Permission.MESSAGE_HISTORY))
                && (!poll || member.hasPermission(Permission.ADMINISTRATOR)
                    || (PermissionUtil.getEffectivePermission(channel, member) & SEND_POLLS) != 0);
    }

    private static List<String> roles(Member member) {
        List<String> keys = new ArrayList<>();
        if (member != null) for (var role : member.getRoles()) {
            keys.add(role.getId());
            keys.add(role.getName());
        }
        return keys;
    }

    private static JsonObject message(String role, String content) {
        var message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    private static void notice(TextChannel channel, String text) {
        channel.sendMessage(text).allowedMentions(List.of()).mentionRepliedUser(false).queue(ok -> {}, error -> {});
    }

    @Override public void close() {
        closed = true;
        approvals.close();
        // Drain queued work: prepare() no-ops after close, but reservation cleanup still runs.
        executor.shutdown();
    }
}
