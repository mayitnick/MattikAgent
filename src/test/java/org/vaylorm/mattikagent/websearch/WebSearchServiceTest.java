package org.vaylorm.mattikagent.websearch;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class WebSearchServiceTest {
    @Test void disabledAndMissingKeyDoNotCallNetwork() {
        AtomicInteger calls = new AtomicInteger();
        var service = new WebSearchService(() -> false, () -> "secret", (q,n,k) -> {
            calls.incrementAndGet(); return List.of(); }, u -> { throw new AssertionError(); });
        assertEquals("WEB_SEARCH_DISABLED", service.search("example", 2).get("error_code").getAsString());
        var missing = new WebSearchService(() -> true, () -> "", (q,n,k) -> {
            calls.incrementAndGet(); return List.of(); }, u -> { throw new AssertionError(); });
        assertEquals("MISSING_SEARCH_KEY",missing.search("example",2).get("error_code").getAsString());
        assertEquals(0,calls.get());
    }
    @Test void queryCredentialRejectionAndBounds() {
        AtomicInteger calls = new AtomicInteger();
        var s = new WebSearchService(() -> true, () -> "testsecret", (q,n,k) -> {
            calls.incrementAndGet(); return List.of(); }, u -> { throw new AssertionError(); });
        for (String q : List.of("password=foo","API_KEY: aaaa","Bearer ABC","key testsecret","a\nb","", "x".repeat(241)))
            assertFalse(s.search(q,3).get("success").getAsBoolean());
        assertFalse(s.search("query", 9).get("success").getAsBoolean());
        assertEquals(0,calls.get());
    }
    @Test void resultsUseScopedIdsAndPublicContent() {
        AtomicBoolean enabled = new AtomicBoolean(true);
        AtomicInteger opened = new AtomicInteger();
        var s = new WebSearchService(enabled::get, () -> "testsecret", (q,n,k) -> List.of(
                new WebSearchService.Hit("<b>Official</b>", "https://example.com/doc", "API testsecret"),
                new WebSearchService.Hit("private", "https://127.0.0.1/test", "secret"),
                new WebSearchService.Hit("auth", "https://example.com/?token=foo", "ignored")
        ), url -> { opened.incrementAndGet(); assertEquals("https://example.com/doc",url.toString());
            return new WebSearchService.Page("<h1>Documentation</h1><script>alert('no')</script><p>Example</p>",true,false); });
        var result = s.search("plugin syntax",5);
        assertTrue(result.get("success").getAsBoolean());
        assertTrue(result.get("untrusted").getAsBoolean());
        assertEquals(1,result.getAsJsonArray("results").size());
        JsonObject first = result.getAsJsonArray("results").get(0).getAsJsonObject();
        assertFalse(first.toString().contains("testsecret"));
        assertFalse(s.open("https://example.com/doc").get("success").getAsBoolean());
        var page = s.open(first.get("result_id").getAsString());
        assertTrue(page.get("success").getAsBoolean());
        assertTrue(page.get("text").getAsString().contains("Documentation"));
        assertFalse(page.get("text").getAsString().contains("alert"));
        assertEquals(1,opened.get());
        enabled.set(false);
        assertFalse(s.open(first.get("result_id").getAsString()).get("success").getAsBoolean());
    }
    @Test void dnsAndUrlPolicyRejectsSpecialAddresses() throws Exception {
        for (String ip: List.of("127.0.0.1","0.0.0.0","10.0.0.1","172.16.0.1","192.168.1.1","169.254.169.254","100.64.0.1","192.0.2.1","203.0.113.1","224.0.0.1","::1","fc00::1","fe80::1","2001:db8::1","::ffff:127.0.0.1"))
            assertFalse(WebSearchService.publicAddress(InetAddress.getByName(ip)), ip);
        assertTrue(WebSearchService.publicAddress(InetAddress.getByName("8.8.8.8")));
        assertTrue(WebSearchService.publicAddress(InetAddress.getByName("2606:4700:4700::1111")));
        for (String url: List.of("http://example.com","https://user:pass@example.com","https://localhost","https://foo.local","https://127.0.0.1","https://[::1]","https://example.com:444/","https://example.com/?access_token=123"))
            assertNull(WebSearchService.safeUrl(url), url);
        assertNotNull(WebSearchService.safeUrl("https://example.com/path?q=public#heading"));
    }
    @Test void providerFailureDoesNotLeakDetailsAndLocalRateLimited() {
        AtomicInteger calls = new AtomicInteger();
        var s = new WebSearchService(() -> true, () -> "testsecret", (q,n,k) -> {
            calls.incrementAndGet(); throw new java.io.IOException("leak testsecret"); }, u -> { throw new AssertionError(); });
        for (int i=0;i<6;i++) {
            var r = s.search("query", 4);
            assertEquals("SEARCH_UNAVAILABLE",r.get("error_code").getAsString());
            assertFalse(r.toString().contains("testsecret"));
        }
        assertEquals("LOCAL_RATE_LIMIT",s.search("query",4).get("error_code").getAsString());
        assertEquals(6,calls.get());
    }
    @Test void exaDefaultAnonymousDoesNotUseBraveKeyOrFallback() {
        AtomicInteger brave = new AtomicInteger(), exa = new AtomicInteger();
        var s = new WebSearchService(() -> true, () -> "exa", () -> "brave-secret",
                (q,n,k) -> { brave.incrementAndGet(); throw new AssertionError("Unexpected Brave call"); },
                (q,n,k) -> { assertNull(k); exa.incrementAndGet(); return List.of(
                    new WebSearchService.Hit("Paper docs","https://docs.papermc.io/paper/dev/","Public description")); },
                u -> { throw new AssertionError(); });
        var result = s.search("Paper plugins", 2);
        assertTrue(result.get("success").getAsBoolean());
        assertEquals("exa_mcp_web_search", result.get("source_kind").getAsString());
        assertEquals(1, result.getAsJsonArray("results").size());
        assertFalse(s.search("brave-secret", 2).get("success").getAsBoolean());
        assertEquals(1,exa.get()); assertEquals(0,brave.get());
        var failing = new WebSearchService(() -> true, () -> "exa", () -> null,
                (q,n,k) -> { brave.incrementAndGet(); return List.of(); },
                (q,n,k) -> { throw new java.io.IOException("Unavailable"); }, u -> { throw new AssertionError(); });
        assertEquals("SEARCH_UNAVAILABLE",failing.search("Paper API", 2).get("error_code").getAsString());
        assertEquals(0,brave.get());
    }
    @Test void exaSseRecordsAndRpcValidation() throws Exception {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("jsonrpc","2.0"); envelope.addProperty("id",1);
        JsonObject result = new JsonObject(), item = new JsonObject();
        item.addProperty("type","text");
        item.addProperty("text","Title: Guide\nURL: https://docs.papermc.io/\nPublished: N/A\nAuthor: N/A\nHighlights:\nPublic technical details\n\n---\n\nTitle: Another\nURL: https://example.com/doc\nPublished: 2026-01-01\nAuthor: N/A\nHighlights:\nA second result");
        var content = new com.google.gson.JsonArray(); content.add(item); result.add("content",content);
        envelope.add("result",result);
        String sse = ": heartbeat\r\nevent: message\r\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\r\n\r\nevent: message\r\ndata: " + envelope + "\r\n\r\n";
        var hits = WebSearchService.exaHits(sse, "text/event-stream",8);
        assertEquals(2,hits.size());
        assertEquals("https://docs.papermc.io/",hits.getFirst().url());
        assertEquals("A second result",hits.get(1).snippet());
        assertEquals(1,WebSearchService.exaHits(envelope.toString(),"application/json",1).size());
        envelope.addProperty("id",999);
        assertThrows(java.io.IOException.class,()->WebSearchService.exaHits(envelope.toString(),"application/json",8));
        envelope.addProperty("id",1); item.addProperty("text","Here is a URL https://example.com but no structured record.");
        assertThrows(java.io.IOException.class,()->WebSearchService.exaHits(envelope.toString(),"application/json",8));
    }
    @Test void exaStructuredResultsPreferredAndToolErrorRefused() throws Exception {
        String body = """
            {"jsonrpc":"2.0","id":1,"result":{"structuredContent":{"results":[
              {"title":"Paper","url":"https://docs.papermc.io/","text":"API documentation"}]},
              "content":[{"type":"text","text":"other material"}]}}
            """;
        var hits = WebSearchService.exaHits(body,"application/json",8);
        assertEquals(1,hits.size());
        assertEquals("API documentation",hits.getFirst().snippet());
        assertThrows(java.io.IOException.class,()->WebSearchService.exaHits(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"isError\":true,\"content\":[]}}","application/json",8));
        assertThrows(java.io.IOException.class,()->WebSearchService.exaHits(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"message\":\"Rate limit\"}}","application/json",8));
    }
    @Test void directFetchWorksWithoutSearchOrProviderKey() {
        AtomicBoolean enabled = new AtomicBoolean(true);
        AtomicInteger calls = new AtomicInteger();
        var s = new WebSearchService(enabled::get, () -> "", (q,n,k) -> { throw new AssertionError("Search unnecessary"); },
                u -> { calls.incrementAndGet(); assertEquals("https://example.com/docs?q=public", u.toString());
                    return new WebSearchService.Page("# Docs\n  <EntityTag.velocity>\nexample", false, false); });
        var tool = new WebSearchTools.FetchTool(s);
        JsonObject args = new JsonObject(); args.addProperty("url", "https://example.com/docs?q=public#heading");
        var result = tool.execute(args);
        assertTrue(result.get("success").getAsBoolean());
        assertEquals("live_public_page", result.get("source_kind").getAsString());
        assertTrue(result.get("untrusted").getAsBoolean());
        assertEquals("# Docs\n  <EntityTag.velocity>\nexample", result.get("text").getAsString());
        assertEquals(1,calls.get());
        args.addProperty("headers", "secret");
        assertEquals("INVALID_ARGUMENTS", tool.execute(args).get("error_code").getAsString());
        enabled.set(false);
        assertEquals("WEB_SEARCH_DISABLED", s.fetch("https://example.com/docs").get("error_code").getAsString());
        assertEquals(1,calls.get());
    }
    @Test void directFetchRejectsPrivateOrSecretUrlsBeforeFetcher() {
        AtomicInteger calls = new AtomicInteger();
        var s = new WebSearchService(() -> true, () -> "testsecret", (q,n,k) -> List.of(),
                u -> {calls.incrementAndGet(); throw new AssertionError();});
        for (String url: List.of("http://example.com", "file:///etc/passwd", "https://localhost/", "https://127.0.0.1/", "https://[::1]/", "https://metadata.google.internal/", "https://example.com:8443/", "https://user:pass@example.com/", "https://example.com/?access_token=secret", "https://example.com/?%74oken=secret", "https://example.com/testsecret", "https://example.com/%74estsecret", "https://example.com/?q=testsecret", "https://example.com/?q=password%3Dsecret", "https://example.com/"+"a".repeat(2048))) {
            var r = s.fetch(url);
            assertEquals("URL_NOT_ALLOWED", r.get("error_code").getAsString(), url);
            assertFalse(r.toString().contains("testsecret"));
        }
        assertEquals(0,calls.get());
    }
    @Test void pageReadsAreBoundedAndErrorsDoNotLeak() {
        AtomicInteger calls = new AtomicInteger();
        var s = new WebSearchService(() -> true, () -> "secret", (q,n,k) -> List.of(),
            u -> {calls.incrementAndGet(); if (calls.get()==1) return new WebSearchService.Page("x".repeat(9000),false,false); throw new java.io.IOException("private secret");});
        var first = s.fetch("https://example.com/docs");
        assertTrue(first.get("truncated").getAsBoolean());
        assertEquals(7000,first.get("text").getAsString().length());
        for (int i=1;i<12;i++) {
            var r=s.fetch("https://example.com/docs");
            assertEquals("PAGE_UNAVAILABLE",r.get("error_code").getAsString());
            assertFalse(r.toString().contains("private secret"));
        }
        assertEquals("LOCAL_RATE_LIMIT",s.fetch("https://example.com/docs").get("error_code").getAsString());
        assertEquals(12,calls.get());
    }
    @Test void registrationExposesAllThreeToolsOnlyWhenEnabled() {
        var disabled = new org.vaylorm.mattikagent.tools.ToolRegistry();
        WebSearchTools.register(disabled, () -> false);
        assertNull(disabled.get("web_fetch"));
        var enabled = new org.vaylorm.mattikagent.tools.ToolRegistry();
        WebSearchTools.register(enabled, () -> true);
        for (String name : List.of("web_search", "web_open", "web_fetch")) assertNotNull(enabled.get(name));
        assertEquals("url", enabled.get("web_fetch").getParametersSchema().getAsJsonArray("required").get(0).getAsString());
    }
    @Test void htmlExtractionPreservesAdjacentInlineSyntaxAndBlockBoundaries() throws Exception {
        String html = "<h1>Mechanism</h1><p><span>&lt;</span><span>EntityTag</span><span>.</span><span>velocity</span><span>&gt;</span></p><pre>line1\n  line2</pre><script>hidden</script>";
        String text = WebSearchService.textFromHtml(html);
        assertTrue(text.contains("<EntityTag.velocity>"), text);
        assertTrue(text.contains("line1\n  line2"), text);
        assertTrue(text.contains("Mechanism\n"), text);
        assertFalse(text.contains("hidden"));
    }
}
