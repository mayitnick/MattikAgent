package org.vaylorm.mattikagent.documentation;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DocumentationServiceTest {
    private static AgentConfig cfg(boolean enabled, boolean network, List<String> sources) {
        return AgentConfig.fromMap(Map.of("agent", Map.of("documentation", Map.of(
                "enabled", enabled, "allow_network", network, "sources", sources))));
    }
    private static final Clock NOW = Clock.fixed(Instant.parse("2026-12-29T12:00:00Z"), ZoneOffset.UTC);

    @Test void defaultRegistrationAndOfflinePermissionLookup() {
        AgentConfig initial = AgentConfig.fromMap(Map.of());
        assertTrue(initial.isDocumentationEnabled());
        assertTrue(initial.isDocumentationNetworkAllowed());
        assertEquals(List.of("*"), initial.getDocumentationSources());
        ToolRegistry registry = new ToolRegistry();
        DocumentationTools.register(registry, () -> initial);
        assertNotNull(registry.get("search_docs"));
        assertNotNull(registry.get("open_docs"));

        var calls = new AtomicInteger();
        var service = new DocumentationService(() -> cfg(true, false, List.of("*")), NOW,
                s -> { calls.incrementAndGet(); throw new IOException("not expected"); });
        var result = service.search("ExecutableItems item permission denied", "EI");
        var first = result.getAsJsonArray("matches").get(0).getAsJsonObject();
        assertEquals("ei.permissions", first.get("source_id").getAsString());
        assertTrue(first.get("catalog_note").getAsString().contains("ei.item.{id}"));
        assertEquals("https://splugins.net/docs/executableitems/commands-and-permissions", first.get("url").getAsString());
        var opened = service.open("ei.permissions", "specific item permission", null);
        assertEquals("catalog_fallback", opened.get("source_kind").getAsString());
        assertEquals("NETWORK_DISABLED", opened.get("status").getAsString());
        assertFalse(opened.has("retrieved_at"));
        assertEquals(0, calls.get());
    }

    @Test void offlineActivatorGuideGivesFocusedVersionSensitiveRightClickExample() {
        var service = new DocumentationService(() -> cfg(true, false, List.of("*")), NOW,
                s -> { throw new AssertionError("offline reference must not fetch"); });
        var result = service.open("ei.activators", "right click main hand cooldown", null);
        assertEquals("catalog_fallback", result.get("source_kind").getAsString());
        String note = result.get("catalog_note").getAsString();
        assertTrue(note.contains("PLAYER_RIGHT_CLICK"));
        assertTrue(note.contains("detailedSlots: [-1]"));
        assertTrue(note.contains("usageModification: 0"));
        assertTrue(note.contains("isCooldownInTicks is false"));
        assertTrue(note.contains("minecraft:night_vision 15 0 true"));
        assertTrue(note.contains("Use requested values"));
        assertTrue(note.contains("HOLD/NO_HOLD is a different mechanic"));
        assertTrue(note.contains("version-sensitive"));
    }

    @Test void exactAllowlistAndDisabledRegistrationFailClosed() throws Exception {
        var calls = new AtomicInteger();
        var service = new DocumentationService(() -> cfg(true, true, List.of("ei.permissions")), NOW,
                s -> { calls.incrementAndGet(); return new DocumentationService.Page("permission docs", false); });
        assertEquals("SOURCE_NOT_ALLOWED", service.open("https://127.0.0.1/admin", "", null).get("error_code").getAsString());
        assertEquals("SOURCE_NOT_ALLOWED", service.open("https://splugins.net/docs/executableitems/commands-and-permissions", "", null).get("error_code").getAsString());
        assertEquals("SOURCE_NOT_ALLOWED", service.open("skript.effects", "", null).get("error_code").getAsString());
        assertEquals(0, calls.get());
        assertEquals(1, service.search("EI permission", "").getAsJsonArray("matches").size());

        JsonObject bad = new JsonObject(); bad.addProperty("source_id", "ei.permissions"); bad.addProperty("url", "http://localhost");
        assertFalse(new DocumentationTools.OpenTool(service).execute(bad).get("success").getAsBoolean());
        assertEquals(0, calls.get());
        ToolRegistry registry = new ToolRegistry();
        DocumentationTools.register(registry, () -> cfg(false, true, List.of("*")));
        assertNull(registry.get("search_docs"));
        assertNull(registry.get("open_docs"));
        assertTrue(new DocumentationService(() -> cfg(true, false, List.of()), NOW, s -> null)
                .search("EI permission", "").getAsJsonArray("matches").isEmpty());
    }

    @Test void networkResponseIsBoundedRelevantAndCached() {
        AtomicInteger calls = new AtomicInteger();
        String page = "filler ".repeat(1200) + "Permission node ei.item.{id} for item use. " + "after ".repeat(1800);
        var service = new DocumentationService(() -> cfg(true, true, List.of("*")), NOW,
                s -> { calls.incrementAndGet(); assertEquals("ei.permissions", s.id()); return new DocumentationService.Page(page, false); });
        var r = service.open("ei.permissions", "Permission node ei.item", null);
        assertEquals("live_documentation", r.get("source_kind").getAsString());
        assertEquals(NOW.instant().toString(), r.get("retrieved_at").getAsString());
        assertTrue(r.get("excerpt").getAsString().contains("ei.item.{id}"));
        assertTrue(r.get("excerpt").getAsString().length() <= DocumentationService.MAX_EXCERPT);
        assertTrue(r.get("offset").getAsInt() > 0);
        assertFalse(r.get("cache_hit").getAsBoolean());
        assertTrue(r.has("next_offset"));
        var next = service.open("ei.permissions", "", r.get("next_offset").getAsInt());
        assertTrue(next.get("cache_hit").getAsBoolean());
        assertEquals(1, calls.get());
        assertTrue(next.get("excerpt").getAsString().startsWith(page.substring(next.get("offset").getAsInt(), next.get("offset").getAsInt() + 10)));
    }

    @Test void unavailableFetchIsExplicitAndTemporarilyCached() {
        AtomicInteger calls = new AtomicInteger();
        var service = new DocumentationService(() -> cfg(true, true, List.of("*")), NOW,
                s -> { calls.incrementAndGet(); throw new IOException("secret transport internal message"); });
        var r = service.open("ei.permissions", "", null);
        assertEquals("catalog_fallback", r.get("source_kind").getAsString());
        assertEquals("FETCH_UNAVAILABLE", r.get("status").getAsString());
        assertFalse(r.has("retrieved_at"));
        assertFalse(r.toString().contains("secret transport"));
        service.open("ei.permissions", "", null);
        assertEquals(1, calls.get());
    }

    @Test void htmlStripsActiveContentAndPreservesDocumentFacts() throws Exception {
        var page = DocumentationService.extractHtml("<html><head><style>.SECRET{}</style><script>SECRET</script></head><body>"
                + "<h2>Permissions</h2><p>Use <code>ei.item.{id}</code> &amp; a narrow node.</p><script>SECRET</script>"
                + "<div>Second paragraph</div></body></html>");
        assertTrue(page.text().contains("ei.item.{id}"));
        assertTrue(page.text().contains("&"));
        assertFalse(page.text().contains("SECRET"));
        assertTrue(page.text().contains("Second paragraph"));
    }

    @Test void directDnsRejectsSpecialRangesAndUnapprovedName() throws Exception {
        for (String s : List.of("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.3.4", "100.64.0.1",
                "169.254.169.254", "0.0.0.0", "224.1.1.1", "198.18.0.1", "192.0.2.1",
                "198.51.100.1", "203.0.113.1", "::1", "fc00::1", "fe80::1", "2001:db8::1",
                "2002:7f00:1::1", "::ffff:127.0.0.1")) {
            assertFalse(DocumentationService.isPublic(InetAddress.getByName(s)), s);
        }
        assertTrue(DocumentationService.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(DocumentationService.isPublic(InetAddress.getByName("2606:4700:4700::1111")));
        assertThrows(java.net.UnknownHostException.class, () -> DocumentationService.publicAddresses("localhost"));
    }

    @Test void sourceOutputIsLimitedEvenForLargeDocument() {
        var service = new DocumentationService(() -> cfg(true, true, List.of("*")), NOW,
                s -> new DocumentationService.Page("a".repeat(DocumentationService.MAX_TEXT + 100), false));
        var r = service.open("ei.permissions", "", null);
        assertTrue(r.get("page_truncated").getAsBoolean());
        assertTrue(r.get("excerpt").getAsString().length() <= DocumentationService.MAX_EXCERPT);
        assertEquals(DocumentationService.MAX_EXCERPT, r.get("next_offset").getAsInt());
    }

    @Test void denizenPublicSymbolUsesFixedCategoryAndIndependentCache() {
        var calls = new AtomicInteger();
        var service = new DocumentationService(() -> cfg(true, true, List.of("denizen.tags","denizen.mechanisms","ei.permissions")), NOW,
                source -> {calls.incrementAndGet();return new DocumentationService.Page("Public meta entry",false);});
        var first = service.open("denizen.tags","velocity",null,"EntityTag.velocity");
        assertEquals("https://meta.denizenscript.com/Docs/Tags/entitytag.velocity",first.get("url").getAsString());
        assertEquals("live_documentation",first.get("source_kind").getAsString());
        service.open("denizen.tags","",null,"EntityTag.velocity");assertEquals(1,calls.get());
        service.open("denizen.tags","",null,"EntityTag.location");assertEquals(2,calls.get());
        assertEquals("INVALID_SYMBOL",service.open("denizen.tags","",null,"../../admin").get("error_code").getAsString());
        assertEquals("INVALID_SYMBOL",service.open("denizen.tags","",null,"https://127.0.0.1").get("error_code").getAsString());
        assertEquals("INVALID_SYMBOL",service.open("ei.permissions","",null,"private").get("error_code").getAsString());
        assertEquals("SOURCE_NOT_ALLOWED",service.open("denizen.events","",null,"player joins").get("error_code").getAsString());
        assertEquals(2,calls.get());
    }
}
