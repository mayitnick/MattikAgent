package org.vaylorm.mattikagent.linked;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class LinkedTaskContinuityTest {
    private static final UUID PLAYER = UUID.randomUUID(), OTHER = UUID.randomUUID();
    private static final DiscordTaskScope ORIGIN = new DiscordTaskScope("111","222","333");
    private static final DiscordTaskScope SAME_CHANNEL_OTHER = new DiscordTaskScope("111","222","444");
    private static final DiscordTaskScope OTHER_CHANNEL = new DiscordTaskScope("111","999","333");
    private static final class Directory implements VerifiedAccountLinks.Directory {
        final Map<UUID,String> forward = new HashMap<>();
        final Map<String,UUID> reverse = new HashMap<>();
        public String discordFor(UUID player) { return forward.get(player); }
        public UUID playerFor(String discord) { return reverse.get(discord); }
        void link(UUID p, String d) { forward.put(p,d); reverse.put(d,p); }
    }

    @Test void optionalFeaturesDefaultOff() {
        var cfg = org.vaylorm.mattikagent.config.AgentConfig.fromMap(Map.of());
        assertFalse(cfg.isLinkedAdminEnabled()); assertFalse(cfg.isPrivateAgentChatEnabled());
        var on = org.vaylorm.mattikagent.config.AgentConfig.fromMap(Map.of("discord",Map.of("linked_admin",Map.of("enabled",true)),
                "agent",Map.of("private_chat_enabled",true)));
        assertTrue(on.isLinkedAdminEnabled()); assertTrue(on.isPrivateAgentChatEnabled());
    }

    @Test void linkRequiresReciprocityAndFailsClosedOnMissingOrUnavailable() {
        var dir = new Directory(); var links = new VerifiedAccountLinks(dir);
        dir.forward.put(PLAYER,"333");
        assertTrue(links.discordFor(PLAYER).isEmpty());
        dir.reverse.put("333",OTHER);
        assertTrue(links.discordFor(PLAYER).isEmpty());
        dir.link(PLAYER,"333");
        assertEquals("333",links.discordFor(PLAYER).orElseThrow());
        assertEquals(PLAYER,links.playerFor("333").orElseThrow());
        var unavailable = new VerifiedAccountLinks(new VerifiedAccountLinks.Directory() {
            public String discordFor(UUID player) { throw new IllegalStateException(); }
            public UUID playerFor(String discord) { throw new NoSuchMethodError(); }
        });
        assertTrue(unavailable.discordFor(PLAYER).isEmpty());
        assertTrue(unavailable.playerFor("333").isEmpty());
    }

    @Test void taskScopeAndCurrentPermissionsRestrictEveryLookup() {
        var dir = new Directory(); dir.link(PLAYER,"333"); dir.link(OTHER,"444");
        var allow = new HashSet<>(List.of(ORIGIN,SAME_CHANNEL_OTHER));
        var enabled = new AtomicBoolean(true);
        var now = new AtomicLong();
        var bridge = new LinkedTaskContinuity(new VerifiedAccountLinks(dir),allow::contains,enabled::get,now::get);
        var usage = new AtomicLong(100);
        var operations = new AtomicLong(0);
        assertTrue(bridge.track("card-one",ORIGIN,()->"engine-one",usage::get,usage::get,operations::get));
        assertTrue(bridge.track("card-other",SAME_CHANNEL_OTHER,()->"engine-other",()->500L,()->500L));
        assertTrue(bridge.track("unallowed-channel",OTHER_CHANNEL,()->"engine-private",()->77L,()->77L));
        now.set(TimeUnit.SECONDS.toNanos(25)); usage.set(5000); operations.set(4);
        var snapshot = bridge.progressFor(PLAYER,true);
        assertEquals(1,snapshot.size());
        assertEquals("engine-one",snapshot.getFirst().route().engineTaskId());
        assertEquals(25,snapshot.getFirst().elapsedSeconds());
        assertEquals(5000,snapshot.getFirst().currentSliceTokens());
        assertEquals(4,snapshot.getFirst().completedOperations());
        assertEquals(1,bridge.progressFor(OTHER,true).size());
        assertTrue(bridge.progressFor(PLAYER,false).isEmpty());
        assertTrue(bridge.continuationFor(PLAYER,true,"engine-other").isEmpty());
        assertTrue(bridge.continuationFor(PLAYER,true,"engine-private").isEmpty());
        var route = bridge.continuationFor(PLAYER,true,"card-one").orElseThrow();
        assertEquals("discord_222",route.originalSessionId());
        assertEquals("discord:333",route.originalActorKey());
        assertTrue(bridge.authorized(PLAYER,true,route));
        assertFalse(bridge.authorized(OTHER,true,route));
        allow.remove(ORIGIN);
        assertTrue(bridge.progressFor(PLAYER,true).isEmpty());
        assertTrue(bridge.continuationFor(PLAYER,true,"card-one").isEmpty());
        assertFalse(bridge.authorized(PLAYER,true,route));
        enabled.set(false);
        assertFalse(bridge.track("disabled",ORIGIN,()->"x",()->0,()->0));
    }

    @Test void terminalRetainsOriginalScopeAndOnlyCurrentOwnerMayReceiveOrResume() {
        var dir = new Directory(); dir.link(PLAYER,"333"); dir.link(OTHER,"444");
        var allow = new AtomicBoolean(true);
        var bridge = new LinkedTaskContinuity(new VerifiedAccountLinks(dir),s->allow.get(),()->true);
        bridge.track("card",ORIGIN,()->"engine",()->123,()->123);
        var terminal = bridge.finish("card","Paused","Private result",true).orElseThrow();
        assertEquals("Private result",terminal.privatePreview());
        assertEquals(PLAYER,bridge.recipient(terminal).orElseThrow());
        assertTrue(bridge.progressFor(PLAYER,true).isEmpty());
        assertFalse(bridge.stillActive(terminal.route()));
        assertEquals(ORIGIN,bridge.continuationFor(PLAYER,true,"engine").orElseThrow().originalScope());
        var resume = bridge.parkedFor(PLAYER,true,"engine").orElseThrow();
        assertTrue(bridge.claimParked(resume));
        assertFalse(bridge.claimParked(resume)); // duplicate click cannot queue twice
        bridge.restoreParked(resume); // failed quota/admission preserves checkpoint
        assertTrue(bridge.parkedFor(PLAYER,true,"engine").isPresent());

        assertTrue(bridge.continuationFor(OTHER,true,"engine").isEmpty());
        assertTrue(bridge.continuationFor(PLAYER,false,"engine").isEmpty());
        dir.reverse.remove("333");
        assertTrue(bridge.recipient(terminal).isEmpty());
        assertTrue(bridge.continuationFor(PLAYER,true,"engine").isEmpty());
        dir.link(PLAYER,"333");
        allow.set(false);
        assertTrue(bridge.recipient(terminal).isEmpty());
        assertTrue(bridge.continuationFor(PLAYER,true,"engine").isEmpty());
    }

    @Test void ambiguousOrUnknownTaskNeverRedirectsUserHistory() {
        var dir = new Directory(); dir.link(PLAYER,"333");
        var bridge = new LinkedTaskContinuity(new VerifiedAccountLinks(dir),s->true,()->true);
        bridge.track("one",ORIGIN,()->"same-engine",()->0,()->0);
        bridge.track("two",OTHER_CHANNEL,()->"same-engine",()->0,()->0);
        assertTrue(bridge.continuationFor(PLAYER,true,"same-engine").isEmpty());
        assertEquals(ORIGIN,bridge.continuationFor(PLAYER,true,"one").orElseThrow().originalScope());
        assertTrue(bridge.continuationFor(PLAYER,true,"").isEmpty());
        bridge.finish("one","Done","",false);
        assertTrue(bridge.continuationFor(PLAYER,true,"one").isEmpty());
    }

    @Test void privateChatIsOptInAndPerLoginWithPermissionRecheckAndGenerationGuard() {
        var mode = new PrivateAgentChatMode();
        assertEquals(0,mode.generation(PLAYER));
        assertFalse(mode.enable(PLAYER,false));
        assertTrue(mode.enable(PLAYER,true));
        long first = mode.generation(PLAYER);
        assertTrue(mode.authorize(PLAYER,first,true));
        assertFalse(mode.active(OTHER));
        mode.disable(PLAYER); // logout or explicit toggle off
        assertEquals(0,mode.generation(PLAYER));
        assertTrue(mode.enable(PLAYER,true));
        long second = mode.generation(PLAYER);
        assertNotEquals(first,second);
        assertFalse(mode.authorize(PLAYER,first,true)); // queued pre-logout private message
        assertFalse(mode.authorize(PLAYER,second,false)); // current admin permission revoked
        assertFalse(mode.active(PLAYER));
        mode.enable(PLAYER,true); mode.clear();
        assertFalse(mode.active(PLAYER));
    }
}
