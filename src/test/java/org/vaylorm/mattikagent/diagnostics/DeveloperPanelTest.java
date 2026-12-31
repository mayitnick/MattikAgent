package org.vaylorm.mattikagent.diagnostics;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class DeveloperPanelTest {
    private static final String TASK="11111111-2222-3333-4444-555555555555";
    private static final String TOKEN=Base64.getUrlEncoder().withoutPadding().encodeToString("0123456789abcdefghijklmnopqrstuvwxyz".getBytes(StandardCharsets.US_ASCII));
    static int freePort()throws IOException{try(ServerSocket s=new ServerSocket(0,1,InetAddress.getLoopbackAddress())){return s.getLocalPort();}}
    static JsonObject event(){
        JsonObject o=new JsonObject();o.addProperty("task_id",TASK);o.addProperty("iteration",4);o.addProperty("tool","read_config");
        o.addProperty("target","plugins/secret.yml");o.addProperty("content","SENSITIVE_CONTENT");o.addProperty("reasoning","HIDDEN_THOUGHTS");
        o.addProperty("session_id","USER_PRIVATE");o.addProperty("result_chars",15);o.addProperty("token","REAL_KEY");
        o.addProperty("warning","arbitrary secret");o.addProperty("prompt_tokens",22);return o;
    }
    static class MutableClock extends Clock{
        long ms=1000;public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return Instant.ofEpochMilli(ms);}
    }
    @Test void strictProjectionAndTtl(){
        MutableClock c=new MutableClock();DeveloperEventBuffer b=new DeveloperEventBuffer(c,2,1000,false);
        b.accept("tool.execution",event());b.accept("tool.execution",event());b.accept("tool.execution",event());
        JsonObject snap=b.snapshot();String text=snap.toString();
        assertEquals(2,snap.getAsJsonArray("events").size());
        for(String forbidden:new String[]{"SENSITIVE_CONTENT","HIDDEN_THOUGHTS","USER_PRIVATE","REAL_KEY","secret.yml","arbitrary secret"})assertFalse(text.contains(forbidden));
        assertTrue(text.contains("read_config"));assertTrue(text.contains(TASK));assertTrue(text.contains("prompt_tokens"));
        JsonObject bad=event();bad.addProperty("tool","credential_should_not_be_visible");bad.addProperty("status","hidden_custom_status");
        b.accept("tool.execution",bad);assertFalse(b.snapshot().toString().contains("credential_should_not_be_visible"));
        b.accept("unknown",event());b.accept("context.shape",event());assertEquals(2,b.snapshot().getAsJsonArray("events").size());
        c.ms+=1001;assertEquals(0,b.snapshot().getAsJsonArray("events").size());
        b.close();b.accept("tool.execution",event());assertEquals(0,b.snapshot().getAsJsonArray("events").size());
    }
    @Test void loopbackPairingAndManualAccess()throws Exception{
        int port=freePort();String base="http://127.0.0.1:"+port;HttpClient client=HttpClient.newHttpClient();
        try(DeveloperPanel panel=DeveloperPanel.start(port,5,60,1,true,TOKEN,"")){
            panel.accept("tool.execution",event());
            var unauth=client.send(HttpRequest.newBuilder(URI.create(base+"/api/events")).GET().build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(401,unauth.statusCode());assertFalse(unauth.body().contains(TASK));
            var root=client.send(HttpRequest.newBuilder(URI.create(base+"/")).GET().build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,root.statusCode());assertTrue(root.body().contains("pair-start"));assertTrue(root.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"));
            assertEquals(403,post(client,base,"/api/pair","https://evil.example","").statusCode());
            var pair=post(client,base,"/api/pair",base,"");assertEquals(200,pair.statusCode());
            String code=JsonParser.parseString(pair.body()).getAsJsonObject().get("code").getAsString();
            String cookie=pair.headers().firstValue("Set-Cookie").orElseThrow();
            assertTrue(cookie.contains("HttpOnly"));assertTrue(cookie.contains("SameSite=Strict"));assertFalse(cookie.contains(code));
            String browser=cookie.split(";")[0];
            assertEquals(429,post(client,base,"/api/pair",base,"").statusCode());
            assertEquals(202,post(client,base,"/api/pair/status",base,browser).statusCode());
            assertFalse(panel.approve("wrong"));assertTrue(panel.approve(code));assertFalse(panel.approve(code));
            assertEquals(401,post(client,base,"/api/pair/status",base,"mattik_pair="+code).statusCode());
            var approved=post(client,base,"/api/pair/status",base,browser);assertEquals(204,approved.statusCode());
            String session=approved.headers().allValues("Set-Cookie").stream().filter(x->x.startsWith("mattik_dev=")).findFirst().orElseThrow().split(";")[0];
            assertEquals(401,post(client,base,"/api/pair/status",base,browser).statusCode());
            var authorized=client.send(HttpRequest.newBuilder(URI.create(base+"/api/events")).header("Cookie",session).GET().build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,authorized.statusCode());assertTrue(authorized.body().contains(TASK));assertFalse(authorized.body().contains("SENSITIVE_CONTENT"));
            var manual=client.send(HttpRequest.newBuilder(URI.create(base+"/api/events")).header("Authorization","Bearer "+TOKEN).GET().build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,manual.statusCode());
            assertEquals(405,post(client,base,"/api/events",base,session).statusCode());
            assertEquals(400,client.send(HttpRequest.newBuilder(URI.create(base+"/api/events?token=bogus")).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            panel.revokeAll();assertEquals(401,client.send(HttpRequest.newBuilder(URI.create(base+"/api/events")).header("Cookie",session).GET().build(),HttpResponse.BodyHandlers.ofString()).statusCode());
            // DNS rebinding: remote-controlled Host not accepted, even when loopback socket is reached.
            try(Socket sock=new Socket("127.0.0.1",port)){
                sock.setSoTimeout(3000);sock.getOutputStream().write(("GET /api/events HTTP/1.1\r\nHost: evil.example\r\nAuthorization: Bearer "+TOKEN+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                assertTrue(new BufferedReader(new InputStreamReader(sock.getInputStream(),StandardCharsets.US_ASCII)).readLine().contains("403"));
            }
        }
        try(ServerSocket s=new ServerSocket(port,1,InetAddress.getByName("127.0.0.1"))){assertTrue(s.isBound());}
    }
    private static HttpResponse<String> post(HttpClient client,String base,String path,String origin,String cookie)throws Exception{
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(base+path)).header("Origin",origin).POST(HttpRequest.BodyPublishers.noBody());
        if(!cookie.isBlank())b.header("Cookie",cookie);return client.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void weakTokenAndPlaintextRemoteOriginRejected()throws Exception{
        assertThrows(IllegalArgumentException.class,()->DeveloperPanel.start(freePort(),5,60,1,false,"weak",""));
        assertThrows(IllegalArgumentException.class,()->DeveloperPanel.start(freePort(),5,60,1,false,null,"http://example.test"));
        try(DeveloperPanel p=DeveloperPanel.start(freePort(),5,60,1,false,null,"https://admin.example.test:8443")){assertEquals("https://admin.example.test:8443",p.baseUrl());}
    }
}
