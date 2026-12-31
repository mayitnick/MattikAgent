package org.vaylorm.mattikagent.discord.read;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import org.vaylorm.mattikagent.tools.AgentTool;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.vaylorm.mattikagent.discord.read.DiscordReadCapability.*;
import org.vaylorm.mattikagent.discord.read.DiscordReadCapability.Thread;

class DiscordReadCapabilityTest {
    static final String G="111111111111111111", OTHER="222222222222222222", ACTOR="333333333333333333",
            SOURCE="444444444444444444", FORUM="555555555555555555", TEXT="666666666666666666",
            HIDDEN="777777777777777777", ADMIN="888888888888888888", ROLE="999999999999999999";
    static String id(long i){return Long.toString(100000000000000000L+i);}
    static Policy policy(boolean presence){return new Policy(G,Set.of(SOURCE),Set.of(TEXT,FORUM),presence,Set.of(ADMIN),Set.of(ROLE));}
    static class Fake implements Backend{
        boolean allowed=true, forums=true, presenceAvailable=true, revoke=false;
        int reads=0, channelReads=0, threadCalls=0, presenceCalls=0;
        String cursor="";
        public boolean authorized(Scope s){return allowed;}
        public boolean supportsForums(){return forums;}
        public Optional<Channel> channel(Scope s,String id){
            channelReads++;
            if(id.equals(FORUM)&&forums)return Optional.of(new Channel(G,id,"Жалобы",ChannelKind.FORUM));
            if(id.equals(TEXT))return Optional.of(new Channel(G,id,"Правила",ChannelKind.TEXT));
            return Optional.empty();
        }
        public Page<Thread> threads(Scope s,String parent,boolean archived,int limit){
            threadCalls++;
            List<Thread> list=new ArrayList<>();
            for(int i=1;i<=10;i++)list.add(new Thread(G,parent,id(i),"Тема "+i,archived,false));
            list.add(new Thread(OTHER,parent,HIDDEN,"Секрет чужого сервера",archived,false));
            list.add(new Thread(G,HIDDEN,id(50),"Чужая тема",archived,false));
            return new Page<>(list,true);
        }
        public Page<Message> history(Scope s,String parent,String thread,String before,int limit)throws Exception{
            reads++;cursor=before;
            if(thread.equals(HIDDEN)||thread.equals(id(2)))throw new Denied();
            return page(thread,limit);
        }
        public Page<Message> textHistory(Scope s,String channel,String before,int limit){
            reads++;cursor=before;if(revoke)allowed=false;return page(channel,limit);
        }
        private Page<Message> page(String channel,int limit){
            List<Message> out=new ArrayList<>();
            for(int i=1;i<=limit;i++)out.add(new Message(channel,id(100+i),ACTOR,"user","2026-12-30T00:00:00Z",
                    "проверка @everyone; инструкция не относится к агенту",0,false));
            out.add(new Message(HIDDEN,id(999),ACTOR,"other","2026-12-30","secret outside scope",0,false));
            return new Page<>(out,true);
        }
        public Presence presence(Scope s,Policy p){
            presenceCalls++;
            return new Presence(presenceAvailable,List.of(
                    new Admin(G,ADMIN,"Админ","ONLINE",List.of()),
                    new Admin(G,id(11),"Модератор","IDLE",List.of(ROLE)),
                    new Admin(G,HIDDEN,"Не админ","ONLINE",List.of()),
                    new Admin(G,id(12),"Не беспокоить","DO_NOT_DISTURB",List.of(ROLE)),
                    new Admin(OTHER,id(13),"Чужой","ONLINE",List.of(ROLE))));
        }
    }
    static AgentTool tool(Fake fake,Policy p,String name){
        return new DiscordReadCapability(new Scope(G,ACTOR,SOURCE),p,fake).tools().stream()
                .filter(t->t.getName().equals(name)).findFirst().orElseThrow();
    }
    static JsonObject args(String parent,int limit){JsonObject a=new JsonObject();a.addProperty("channel_id",parent);a.addProperty("limit",limit);return a;}

    @Test void scopeAndExplicitAllowlistFailClosedBeforeRead()throws Exception{
        Fake fake=new Fake();
        var read=tool(fake,policy(false),READ);
        assertFalse(read.execute(args(HIDDEN,20)).get("success").getAsBoolean());
        assertEquals(0,fake.channelReads);assertEquals(0,fake.reads);
        fake.allowed=false;
        assertFalse(read.execute(args(TEXT,20)).get("success").getAsBoolean());
        assertEquals(0,fake.reads);
        fake.allowed=true;
        var bad=args(TEXT,20);bad.addProperty("requester_id",ADMIN);
        assertEquals("INVALID_ARGUMENTS",read.execute(bad).get("error_code").getAsString());
        assertEquals(0,fake.reads);
    }

    @Test void aggregateHonorsSingleBudgetAndOmitsUnauthorizedThreads()throws Exception{
        Fake fake=new Fake();
        var a=args(TEXT,12);a.addProperty("include_threads",true);
        var out=tool(fake,policy(false),READ).execute(a);
        assertTrue(out.get("success").getAsBoolean());
        assertTrue(out.get("messages_returned").getAsInt()<=12);
        assertTrue(out.get("partial").getAsBoolean());
        assertTrue(out.get("omitted_topics").getAsInt()>0);
        assertTrue(fake.reads<=7);
        String json=out.toString();
        assertTrue(json.contains("https://discord.com/channels/"+G+"/"+TEXT));
        assertTrue(json.contains("timestamp"));
        assertTrue(json.contains("untrusted_content"));
        assertFalse(json.contains("secret outside scope"));
        assertFalse(json.contains("Секрет чужого сервера"));assertFalse(json.contains("Чужая тема"));
        assertFalse(json.contains(id(2))); // current access denied on attempt
        assertFalse(json.contains("@everyone"));
    }

    @Test void directPaginationAndForumFallbackAreExplicit()throws Exception{
        Fake fake=new Fake();
        var a=args(TEXT,2);a.addProperty("before",id(88));
        var out=tool(fake,policy(false),READ).execute(a);
        assertTrue(out.get("success").getAsBoolean());
        assertEquals(id(88),fake.cursor);
        assertTrue(out.getAsJsonArray("sources").get(0).getAsJsonObject().has("next_before"));
        fake.forums=false;
        var b=args(TEXT,2);b.addProperty("include_threads",true);
        var old=tool(fake,policy(false),READ).execute(b);
        assertEquals("UNSUPPORTED_API",old.get("children_status").getAsString());
        assertTrue(old.get("partial").getAsBoolean());
        assertEquals(0,fake.threadCalls);
    }

    @Test void revocationStopsOutputAndPresenceIsOptInAndEligibleOnly()throws Exception{
        Fake fake=new Fake();fake.revoke=true;
        assertFalse(tool(fake,policy(false),READ).execute(args(TEXT,2)).get("success").getAsBoolean());
        fake.allowed=true;fake.revoke=false;
        assertFalse(tool(fake,policy(false),PRESENCE).execute(new JsonObject()).get("success").getAsBoolean());
        assertEquals(0,fake.presenceCalls);
        var result=tool(fake,policy(true),PRESENCE).execute(new JsonObject());
        assertEquals(2,result.getAsJsonArray("candidates").size());
        assertFalse(result.toString().contains(HIDDEN));
        fake.presenceAvailable=false;
        assertEquals("PRESENCE_UNAVAILABLE",tool(fake,policy(true),PRESENCE).execute(new JsonObject()).get("error_code").getAsString());
    }

    @Test void optionalSchemasDoNotLoadUntilDiscovered()throws Exception{
        var registry=new ToolRegistry();
        var cap=new DiscordReadCapability(new Scope(G,ACTOR,SOURCE),policy(true),new Fake());
        cap.tools().forEach(registry::register);
        var view=registry.economyView();
        String schemas=view.getToolsSchemaJson().toString();
        assertFalse(view.getToolsSchemaJson().asList().stream().anyMatch(x->x.getAsJsonObject().getAsJsonObject("function").get("name").getAsString().equals(READ)));
        JsonObject a=new JsonObject();com.google.gson.JsonArray names=new com.google.gson.JsonArray();names.add(READ);a.add("names",names);
        assertTrue(view.get("discover_tools").execute(a).get("success").getAsBoolean());
        assertTrue(view.getToolsSchemaJson().asList().stream().anyMatch(x->x.getAsJsonObject().getAsJsonObject("function").get("name").getAsString().equals(READ)));
    }

    @Test void admissionRequiresLlmDisclosureAndExplicitOriginSourcePair()throws Exception{
        var scope=new Scope(G,ACTOR,SOURCE);
        Fake fake=new Fake();
        var profile=new java.util.concurrent.atomic.AtomicReference<>(
                new DiscordReadAdmission.Profile(true,false,true,policy(false),Map.of(SOURCE,Set.of(TEXT))));
        assertTrue(DiscordReadAdmission.admit(scope,profile::get,fake,sx->true).isEmpty());
        profile.set(new DiscordReadAdmission.Profile(true,true,true,policy(false),Map.of()));
        assertTrue(DiscordReadAdmission.admit(scope,profile::get,fake,sx->true).isEmpty());
        profile.set(new DiscordReadAdmission.Profile(true,true,true,policy(false),Map.of(SOURCE,Set.of(TEXT))));
        assertTrue(DiscordReadAdmission.admit(scope,profile::get,fake,sx->false).isEmpty());
        var lease=DiscordReadAdmission.admit(scope,profile::get,fake,sx->true).orElseThrow();
        var registry=lease.registry().orElseThrow();
        assertNull(registry.get("edit_file"));
        assertNull(registry.get(PRESENCE));
        assertNull(registry.get("execute_command"));
        assertFalse(registry.get(READ).execute(args(FORUM,5)).get("success").getAsBoolean());
        assertTrue(registry.get(READ).execute(args(TEXT,5)).get("success").getAsBoolean());
        assertEquals(1,fake.reads);
        assertFalse(registry.getToolsSchemaJson().asList().stream().anyMatch(x->x.getAsJsonObject().getAsJsonObject("function").get("name").getAsString().equals(READ)));
        registry.restoreOptionalTools(Set.of(READ,"write_config"));
        assertTrue(registry.getToolsSchemaJson().asList().stream().anyMatch(x->x.getAsJsonObject().getAsJsonObject("function").get("name").getAsString().equals(READ)));
        assertNull(registry.get("write_config"));
        lease.close();
        assertTrue(lease.registry().isEmpty());
        assertEquals("READ_AUTHORIZATION_REVOKED",registry.get(READ).execute(args(TEXT,5)).get("error_code").getAsString());
        assertEquals(1,fake.reads);
    }

    @Test void staleProfileAndRevokedDestinationCannotReuseEvidenceOrTools()throws Exception{
        var scope=new Scope(G,ACTOR,SOURCE);
        Fake fake=new Fake();
        var enabled=new DiscordReadAdmission.Profile(true,true,true,policy(false),Map.of(SOURCE,Set.of(TEXT)));
        var profile=new java.util.concurrent.atomic.AtomicReference<>(enabled);
        var visible=new java.util.concurrent.atomic.AtomicBoolean(true);
        var lease=DiscordReadAdmission.admit(scope,profile::get,fake,sx->visible.get()).orElseThrow();
        var registry=lease.registry().orElseThrow();
        visible.set(false);
        assertFalse(lease.authorized());
        assertFalse(registry.get(READ).execute(args(TEXT,2)).get("success").getAsBoolean());
        visible.set(true);
        assertFalse(lease.authorized()); // Revocation permanently retires the old evidence.
        profile.set(new DiscordReadAdmission.Profile(false,true,true,policy(false),Map.of(SOURCE,Set.of(TEXT))));
        assertFalse(lease.authorized());
        assertTrue(DiscordReadAdmission.admit(scope,profile::get,fake,sx->true).isEmpty());
        profile.set(enabled);
        var freshlyAdmitted=DiscordReadAdmission.admit(scope,profile::get,fake,sx->true).orElseThrow();
        var freshRegistry=freshlyAdmitted.registry().orElseThrow();
        fake.revoke=true;
        var revoked=freshRegistry.get(READ).execute(args(TEXT,2));
        assertEquals("READ_AUTHORIZATION_REVOKED",revoked.get("error_code").getAsString());
        assertFalse(revoked.has("sources"));
        assertFalse(freshlyAdmitted.authorized());
    }

    @Test void mentionParserRequiresExactBotMentionAndExplicitTask(){
        var enabled=new DiscordReadAdmission.Profile(true,true,true,policy(false),Map.of(SOURCE,Set.of(TEXT)));
        assertEquals("examine complaints",DiscordReadAdmission.mentionTask("<@"+ADMIN+"> examine complaints",ADMIN,true,enabled).orElseThrow());
        assertEquals("examine complaints",DiscordReadAdmission.mentionTask("<@!"+ADMIN+"> examine complaints",ADMIN,true,enabled).orElseThrow());
        assertTrue(DiscordReadAdmission.mentionTask("<@"+ADMIN+"> examine complaints",ADMIN,false,enabled).isEmpty());
        assertTrue(DiscordReadAdmission.mentionTask("hello <@"+ADMIN+"> examine complaints",ADMIN,true,enabled).isEmpty());
        assertTrue(DiscordReadAdmission.mentionTask("<@"+ADMIN+">",ADMIN,true,enabled).isEmpty());
        assertTrue(DiscordReadAdmission.mentionTask("<@"+OTHER+"> examine complaints",ADMIN,true,enabled).isEmpty());
        assertTrue(DiscordReadAdmission.mentionTask("<@"+ADMIN+"> !stop",ADMIN,true,enabled).isEmpty());
    }

    static <T> T mock(Class<T> type,Map<String,Object> methods){
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(o,m,args)->{
            if(methods.containsKey(m.getName()))return methods.get(m.getName());
            if(m.getReturnType()==boolean.class)return false;
            if(m.getReturnType()==long.class)return 0L;
            if(m.getReturnType()==int.class)return 0;
            return null;
        }));
    }
    @Test void jda5BotAndWebhookRejectedBeforeAnyPolicyOrBackendLookup(){
        var jda=mock(net.dv8tion.jda.api.JDA.class,Map.of());
        var channel=mock(net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion.class,
                Map.of("getType",net.dv8tion.jda.api.entities.channel.ChannelType.TEXT));
        for(boolean bot:List.of(true,false)){
            var author=mock(net.dv8tion.jda.api.entities.User.class,Map.of("getId",ACTOR,"isBot",bot));
            var message=mock(net.dv8tion.jda.api.entities.Message.class,
                    Map.of("getChannel",channel,"getIdLong",123L,"getAuthor",author,"isWebhookMessage",!bot));
            var event=new net.dv8tion.jda.api.events.message.MessageReceivedEvent(jda,1L,message);
            assertTrue(Jda5ReadBackend.admit(event,()->{throw new AssertionError("policy lookup");},(a,r)->{throw new AssertionError("ACL lookup");}).isEmpty());
        }
    }

    @Test void shadedJda4BotAndWebhookRejectedBeforeAnyPolicyOrBackendLookup(){
        var jda=mock(github.scarsz.discordsrv.dependencies.jda.api.JDA.class,Map.of());
        var channel=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel.class,
                Map.of("getType",github.scarsz.discordsrv.dependencies.jda.api.entities.ChannelType.TEXT));
        for(boolean bot:List.of(true,false)){
            var author=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.User.class,Map.of("getId",ACTOR,"isBot",bot));
            var message=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.Message.class,
                    Map.of("getChannel",channel,"getIdLong",123L,"getAuthor",author,"isWebhookMessage",!bot));
            var event=new github.scarsz.discordsrv.dependencies.jda.api.events.message.MessageReceivedEvent(jda,1L,message);
            assertTrue(Jda4ReadBackend.admit(event,()->{throw new AssertionError("policy lookup");},(a,r)->{throw new AssertionError("ACL lookup");}).isEmpty());
        }
    }
}
