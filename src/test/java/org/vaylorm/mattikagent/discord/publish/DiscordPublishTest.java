package org.vaylorm.mattikagent.discord.publish;

import com.google.gson.JsonParser;
import github.scarsz.discordsrv.dependencies.jda.api.Permission;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Member;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.config.AgentConfig;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DiscordPublishTest {
    private static final String DEST = "123456789012345678";
    private static final String REPLY = "223456789012345678";
    private static final PublishApprovals.Origin ORIGIN = new PublishApprovals.Origin("guild", "private", "owner");

    @Test
    void commandEntryDistinguishesDraftAndExplicitAuthorization() {
        assertNull(PublishInput.parse("Мне нравится эта публикация"));
        var ordinary = PublishInput.parse("пожалуйста, опубликуй новый анонс");
        assertEquals(PublishInput.Mode.DRAFT, ordinary.mode());
        assertNull(ordinary.value());
        var naturalTarget = PublishInput.parse("опубликуй объявление в <#" + DEST + "> про рестарт");
        assertEquals(DEST, naturalTarget.value());
        assertFalse(naturalTarget.instruction().contains(DEST));
        assertEquals(PublishInput.Mode.INVALID,
                PublishInput.parse("опубликуй <#" + DEST + "> и <#" + REPLY + ">").mode());
        var explicit = PublishInput.parse("!publish now <#" + DEST + "> анонс");
        assertEquals(PublishInput.Mode.DIRECT, explicit.mode());
        assertEquals(DEST, explicit.value());
        assertEquals("анонс", explicit.instruction());
        var staged = PublishInput.parse("!publish <#" + DEST + "> опрос");
        assertEquals(PublishInput.Mode.DRAFT, staged.mode());
        assertEquals(DEST, staged.value());
        assertEquals(PublishInput.Mode.INVALID,
                PublishInput.parse("!publish approve " + "a".repeat(32) + " изменённый текст").mode());
    }

    @Test
    void adapterCompilesOnlyTheOfficialCreateMessageRoute() {
        var route = DiscordPublish.messageRoute(DEST);
        assertEquals("POST", route.getMethod().name());
        assertEquals("channels/" + DEST + "/messages", route.getCompiledRoute());
        assertThrows(IllegalArgumentException.class, () -> DiscordPublish.messageRoute("1/permissions"));
    }

    @Test
    void producesNativePollAndSuppressesMentions() {
        String raw = """
            {"content":"@everyone","poll":{"question":{"text":"Что выбрать?"},
            "answers":[{"poll_media":{"text":"Да"}},{"poll_media":{"text":"Нет"}}],
            "duration":12,"allow_multiselect":true}}
            """;
        var body = JsonParser.parseString(PublishPayload.normalize(raw, DEST, null)).getAsJsonObject();
        assertEquals("Что выбрать?", body.getAsJsonObject("poll").getAsJsonObject("question").get("text").getAsString());
        assertEquals(2, body.getAsJsonObject("poll").getAsJsonArray("answers").size());
        assertEquals(1, body.getAsJsonObject("poll").get("layout_type").getAsInt());
        assertEquals(0, body.getAsJsonObject("allowed_mentions").getAsJsonArray("parse").size());
        assertFalse(body.getAsJsonObject("allowed_mentions").get("replied_user").getAsBoolean());
        assertFalse(body.has("message_reference"));
    }

    @Test
    void supportsEmbedAndTrustedReplyReferenceOnly() {
        var body = JsonParser.parseString(PublishPayload.normalize(
                """
                {"embeds":[{"title":"Обновление","color":12336,"fields":[{"name":"Версия","value":"1","inline":false}]}]}
                """, DEST, REPLY)).getAsJsonObject();
        var reference = body.getAsJsonObject("message_reference");
        assertEquals(REPLY, reference.get("message_id").getAsString());
        assertEquals(DEST, reference.get("channel_id").getAsString());
        assertTrue(reference.get("fail_if_not_exists").getAsBoolean());
        assertEquals(1, body.getAsJsonArray("embeds").size());
    }

    @Test
    void rejectsUnsupportedRoutesFieldsAndMalformedPolls() {
        for (String extra : List.of(
                "\"route\":\"/webhooks/123\"", "\"method\":\"DELETE\"", "\"authorization\":\"not-a-token\"",
                "\"channel_id\":\"" + DEST + "\"", "\"message_reference\":{}", "\"allowed_mentions\":{\"parse\":[\"everyone\"]}",
                "\"components\":[]", "\"attachments\":[]", "\"flags\":64", "\"tts\":true",
                "\"embeds\":[{\"title\":\"bad\",\"url\":\"https://example.org\"}]",
                "\"poll\":{\"question\":{\"text\":\"q\"},\"answers\":[{\"poll_media\":{\"text\":\"only\"}}]}")) {
            assertThrows(RuntimeException.class, () -> PublishPayload.normalize("{\"content\":\"ok\"," + extra + "}", DEST, null), extra);
        }
        assertThrows(IllegalArgumentException.class, () -> PublishPayload.normalize("{\"content\":\"ok\"}", "../roles", null));
    }

    @Test
    void approvalUsesOnlyExactPreviewOnceAndIsBoundToOperatorOriginAndGuild() {
        var storage = new PublishApprovals(Clock.systemUTC());
        var config = new Object();
        String normalized = PublishPayload.normalize("{\"content\":\"exact\"}", DEST, null);
        String code = storage.stage(ORIGIN, DEST, normalized, config);
        assertNull(storage.consume(code, ORIGIN, config)); // preview isn't ready yet
        storage.ready(code);
        assertNull(storage.consume(code, new PublishApprovals.Origin("guild", "private", "another"), config));
        assertNull(storage.consume(code, new PublishApprovals.Origin("guild", "other", "owner"), config));
        assertNull(storage.consume(code, new PublishApprovals.Origin("different", "private", "owner"), config));
        var approved = storage.consume(code, ORIGIN, config);
        assertEquals(normalized, approved.json());
        assertEquals(DEST, approved.destination());
        assertFalse(approved.json().contains("changed payload"));
        assertNull(storage.consume(code, ORIGIN, config));
    }

    @Test
    void expiryReloadRejectionAndShutdownFailClosed() {
        var now = new AdjustableClock();
        var storage = new PublishApprovals(now);
        var config = new Object();
        String expired = storage.stage(ORIGIN, DEST, "{}", config);
        storage.ready(expired);
        now.millis = 300_000;
        assertNull(storage.consume(expired, ORIGIN, config));
        String old = storage.stage(ORIGIN, DEST, "{}", config);
        storage.ready(old);
        Object newConfig = new Object();
        assertNull(storage.consume(old, ORIGIN, newConfig));
        String cancelled = storage.stage(ORIGIN, DEST, "{}", newConfig);
        storage.discard(cancelled);
        assertNull(storage.consume(cancelled, ORIGIN, newConfig));
        storage.close();
        assertNull(storage.stage(ORIGIN, DEST, "{}", newConfig));
    }

    @Test
    void destinationPermissionMustIncludeBothViewAndWriteAndFeaturePermissions() {
        TextChannel fakeChannel = (TextChannel) Proxy.newProxyInstance(TextChannel.class.getClassLoader(),
                new Class<?>[]{TextChannel.class}, (proxy, method, args) -> { throw new AssertionError(method.getName()); });
        assertFalse(DiscordPublish.canPublish(member(Permission.VIEW_CHANNEL), fakeChannel, false, false, false));
        assertFalse(DiscordPublish.canPublish(member(Permission.MESSAGE_WRITE), fakeChannel, false, false, false));
        var basic = member(Permission.VIEW_CHANNEL, Permission.MESSAGE_WRITE);
        assertTrue(DiscordPublish.canPublish(basic, fakeChannel, false, false, false));
        assertFalse(DiscordPublish.canPublish(basic, fakeChannel, false, true, false));
        assertFalse(DiscordPublish.canPublish(basic, fakeChannel, false, false, true));
    }

    @Test
    void configurationIsOptInAndDestinationListDefaultsToDeny() {
        var disabled = new AgentConfig(Map.of());
        assertFalse(disabled.isDiscordPublishEnabled());
        assertEquals(List.of(), disabled.getDiscordPublishDestinations());
        var enabled = new AgentConfig(Map.of("discord", Map.of("publish",
                Map.of("enabled", true, "destination_channel_ids", List.of(DEST)))));
        assertTrue(enabled.isDiscordPublishEnabled());
        assertEquals(List.of(DEST), enabled.getDiscordPublishDestinations());
    }

    private static Member member(Permission... permissions) {
        Set<Permission> granted = Set.of(permissions);
        return (Member) Proxy.newProxyInstance(Member.class.getClassLoader(), new Class<?>[]{Member.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("hasPermission")) {
                        return granted.containsAll(Arrays.asList((Permission[]) args[args.length - 1]));
                    }
                    throw new AssertionError(method.getName());
                });
    }

    private static final class AdjustableClock extends Clock {
        long millis;
        @Override public long millis() { return millis; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }
}
