package org.vaylorm.mattikagent.diagnostics;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Temporary, loopback-only read-only monitor. No URL secrets, task-control routes or raw event persistence. */
public final class DeveloperPanel implements AutoCloseable {
    private final HttpServer server;
    private final DeveloperEventBuffer buffer;
    private final ExecutorService workers;
    private final ScheduledExecutorService timer;
    private final byte[] expected;
    private final Map<String,byte[]> assets;
    private static final SecureRandom RANDOM=new SecureRandom();
    private record Pair(String code,long expiry,boolean approved){}
    private final Map<String,Pair> pending=new LinkedHashMap<>();
    private long lastPair;
    private final Map<String,Long> sessions=new LinkedHashMap<>();
    private final String baseUrl,externalHost;
    private final AtomicBoolean closed=new AtomicBoolean();
    private DeveloperPanel(HttpServer server,DeveloperEventBuffer buffer,byte[] expected,Map<String,byte[]> assets,int durationMinutes,String baseUrl,String externalHost){
        this.server=server;this.buffer=buffer;this.expected=expected;this.assets=assets;this.baseUrl=baseUrl;this.externalHost=externalHost;
        workers=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16),r->{
            Thread t=new Thread(r,"MattikAgent-DeveloperHttp");t.setDaemon(true);return t;
        },new ThreadPoolExecutor.AbortPolicy());
        timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"MattikAgent-DeveloperExpiry");t.setDaemon(true);return t;});
        server.setExecutor(workers);server.createContext("/",this::handle);server.start();
        timer.scheduleWithFixedDelay(()->{buffer.prune();pruneAuth();},5,5,TimeUnit.SECONDS);
        timer.schedule(this::close,durationMinutes,TimeUnit.MINUTES);
    }
    /** Optional generated 32-byte URL-safe manual-login secret supplied as process environment, not YAML. */
    public static DeveloperPanel start(int port,int capacity,int ttlSeconds,int durationMinutes,boolean details,String token,String externalBase)throws IOException{
        if(port<1||port>65535)throw new IllegalArgumentException("Invalid panel port");
        if(token!=null&&!token.isBlank()&&(!token.matches("[A-Za-z0-9_-]{43,86}")||Base64.getUrlDecoder().decode(token).length<32
                ||token.chars().distinct().count()<12))throw new IllegalArgumentException("Missing strong panel token");
        String externalHost=null,baseUrl="http://127.0.0.1:"+port;
        if(externalBase!=null&&!externalBase.isBlank()){
            URI uri=URI.create(externalBase.strip());
            if(!"https".equals(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null
                    ||!(uri.getPath().isEmpty()||"/".equals(uri.getPath()))||uri.getPort()==0||uri.getPort()>65535)
                throw new IllegalArgumentException("Only a configured HTTPS origin is supported");
            externalHost=uri.getHost().toLowerCase(Locale.ROOT)+(uri.getPort()==-1||uri.getPort()==443?"":":"+uri.getPort());baseUrl="https://"+externalHost;
        }
        Map<String,byte[]> assets=new HashMap<>();
        for(String file:List.of("index.html","style.css","app.js")){
            try(InputStream in=DeveloperPanel.class.getResourceAsStream("/developer-panel/"+file)){
                if(in==null)throw new IOException("Missing panel asset");
                byte[] data=in.readNBytes(131073);if(data.length>131072)throw new IOException("Panel asset too big");assets.put("/"+file,data);
            }
        }
        HttpServer srv=HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),port),8);
        try{return new DeveloperPanel(srv,new DeveloperEventBuffer(Clock.systemUTC(),capacity,1000L*ttlSeconds,details),
                token==null||token.isBlank()?new byte[0]:("Bearer "+token).getBytes(StandardCharsets.US_ASCII),Map.copyOf(assets),Math.clamp(durationMinutes,1,1440),baseUrl,externalHost);}
        catch(RuntimeException e){srv.stop(0);throw e;}
    }
    public String baseUrl(){return baseUrl;}
    private static String randomCode(){byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private static String hash(String secret){
        try{return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private synchronized void pruneAuth(){
        long now=System.currentTimeMillis();pending.values().removeIf(t->t.expiry()<=now);sessions.values().removeIf(t->t<=now);
    }
    private record PairTicket(String browserSecret,String code){}
    private synchronized PairTicket pair(){
        if(closed.get())return null;
        pruneAuth();long now=System.currentTimeMillis();if(pending.size()>=16||now-lastPair<1000)return null;
        lastPair=now;String secret=randomCode(),code=randomCode().substring(0,12);
        pending.put(hash(secret),new Pair(code,now+90_000L,false));return new PairTicket(secret,code);
    }
    public synchronized boolean approve(String code){
        if(closed.get()||code==null||!code.matches("[A-Za-z0-9_-]{12}"))return false;
        pruneAuth();for(var p:pending.entrySet()){
            Pair v=p.getValue();
            if(!v.approved()&&v.code().equals(code)){p.setValue(new Pair(v.code(),v.expiry(),true));return true;}
        }
        return false;
    }
    private synchronized String ready(String browserSecret){
        pruneAuth();if(browserSecret==null||!browserSecret.matches("[A-Za-z0-9_-]{43}"))return null;
        String key=hash(browserSecret);Pair p=pending.get(key);if(p==null||!p.approved())return null;
        pending.remove(key);String secret=randomCode();sessions.put(hash(secret),System.currentTimeMillis()+600_000L);
        while(sessions.size()>16)sessions.remove(sessions.keySet().iterator().next());
        return secret;
    }
    private synchronized boolean pending(String browserSecret){
        pruneAuth();return browserSecret!=null&&browserSecret.matches("[A-Za-z0-9_-]{43}")&&pending.containsKey(hash(browserSecret));
    }
    public synchronized void revokeAll(){pending.clear();sessions.clear();}
    private synchronized boolean session(String secret){
        pruneAuth();return secret!=null&&secret.matches("[A-Za-z0-9_-]{43}")&&sessions.containsKey(hash(secret));
    }
    private synchronized void logout(String secret){if(secret!=null&&secret.matches("[A-Za-z0-9_-]{43}"))sessions.remove(hash(secret));}
    private static String cookie(HttpExchange ex,String key){
        List<String> all=ex.getRequestHeaders().get("Cookie");if(all==null||all.size()!=1||all.getFirst().length()>2048)return null;
        String found=null;for(String part:all.getFirst().split(";")){
            String s=part.strip();if(s.startsWith(key+"=")){if(found!=null)return null;found=s.substring(key.length()+1);}
        }return found;
    }
    public boolean isClosed(){return closed.get();}
    public boolean contextShapeEnabled(){return !closed.get()&&buffer.details();}
    public void accept(String type,JsonElement data){if(!closed.get()&&data!=null)buffer.accept(type,data);}
    private void handle(HttpExchange ex)throws IOException{
        try{
            Headers h=ex.getResponseHeaders();
            h.set("Cache-Control","no-store, max-age=0");h.set("Pragma","no-cache");
            h.set("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            h.set("X-Content-Type-Options","nosniff");h.set("X-Frame-Options","DENY");h.set("Referrer-Policy","no-referrer");
            h.set("Cross-Origin-Resource-Policy","same-origin");h.set("Permissions-Policy","camera=(), microphone=(), geolocation=()");
            if(closed.get()||!ex.getRemoteAddress().getAddress().isLoopbackAddress()){send(ex,403,"text/plain","Forbidden".getBytes(StandardCharsets.UTF_8));return;}
            // Explicit host allowlist blocks DNS rebinding; SSH forwarding should retain this local Host.
            String host=ex.getRequestHeaders().getFirst("Host"),port=String.valueOf(server.getAddress().getPort());
            boolean external=externalHost!=null&&externalHost.equals(host);
            if(!external&&!("127.0.0.1:"+port).equals(host)&&!("localhost:"+port).equals(host)){
                send(ex,403,"text/plain","Forbidden".getBytes(StandardCharsets.UTF_8));return;
            }
            if(ex.getRequestURI().getRawQuery()!=null){send(ex,400,"text/plain",new byte[0]);return;}
            String path=ex.getRequestURI().getRawPath();
            if("POST".equals(ex.getRequestMethod())&&Set.of("/api/pair","/api/pair/status","/api/logout").contains(path)){
                String origin=ex.getRequestHeaders().getFirst("Origin");
                String expectedOrigin=(external?"https://":"http://")+host;
                if(!expectedOrigin.equals(origin)){send(ex,403,"text/plain",new byte[0]);return;}
                String suffix="; Path=/; HttpOnly; SameSite=Strict"+(external?"; Secure":"");
                if("/api/logout".equals(path)){
                    logout(cookie(ex,"mattik_dev"));h.set("Set-Cookie","mattik_dev=; Max-Age=0"+suffix);
                    send(ex,204,"text/plain",new byte[0]);return;
                }
                if("/api/pair".equals(path)){
                    PairTicket ticket=pair();
                    if(ticket==null){send(ex,429,"application/json","{}".getBytes(StandardCharsets.UTF_8));return;}
                    h.set("Set-Cookie","mattik_pair="+ticket.browserSecret()+"; Max-Age=90"+suffix);
                    JsonObject out=new JsonObject();out.addProperty("code",ticket.code());out.addProperty("expires_seconds",90);
                    send(ex,200,"application/json; charset=utf-8",out.toString().getBytes(StandardCharsets.UTF_8));return;
                }
                String browser=cookie(ex,"mattik_pair");String secret=ready(browser);
                if(secret==null){send(ex,pending(browser)?202:401,"application/json","{}".getBytes(StandardCharsets.UTF_8));return;}
                h.add("Set-Cookie","mattik_pair=; Max-Age=0"+suffix);
                h.add("Set-Cookie","mattik_dev="+secret+"; Max-Age=600"+suffix);
                send(ex,204,"text/plain",new byte[0]);return;
            }
            if(!"GET".equals(ex.getRequestMethod())){h.set("Allow","GET");send(ex,405,"text/plain",new byte[0]);return;}
            if("/api/events".equals(path)){
                List<String> supplied=ex.getRequestHeaders().get("Authorization");
                boolean authorized=expected.length>0&&supplied!=null&&supplied.size()==1&&supplied.getFirst().length()<=128
                        &&MessageDigest.isEqual(expected,supplied.getFirst().getBytes(StandardCharsets.US_ASCII));
                if(!authorized&&!session(cookie(ex,"mattik_dev"))){send(ex,401,"application/json","{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8));return;}
                send(ex,200,"application/json; charset=utf-8",buffer.snapshot().toString().getBytes(StandardCharsets.UTF_8));return;
            }
            if("/".equals(path))path="/index.html";
            byte[] asset=assets.get(path);
            if(asset==null){send(ex,404,"text/plain",new byte[0]);return;}
            String mime=path.endsWith(".html")?"text/html":path.endsWith(".css")?"text/css":"application/javascript";
            send(ex,200,mime+"; charset=utf-8",asset);
        }finally{ex.close();}
    }
    private static void send(HttpExchange ex,int code,String mime,byte[] data)throws IOException{
        ex.getResponseHeaders().set("Content-Type",mime);
        ex.sendResponseHeaders(code,data.length==0?-1:data.length);
        if(data.length>0)try(OutputStream out=ex.getResponseBody()){out.write(data);}
    }
    @Override public void close(){
        if(!closed.compareAndSet(false,true))return;
        server.stop(0);buffer.close();revokeAll();Arrays.fill(expected,(byte)0);timer.shutdownNow();workers.shutdownNow();
    }
}
