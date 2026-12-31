package org.vaylorm.mattikagent.discord.read;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiPredicate;
import static org.vaylorm.mattikagent.discord.read.DiscordReadCapability.*;
import org.vaylorm.mattikagent.discord.read.DiscordReadCapability.Thread;

/** Typed adapter for the existing authenticated Standalone JDA5 connection.
 * A fresh instance is confined to one task and receives a real guild object from ingress. */
public final class Jda5ReadBackend implements Backend {
    private final Guild guild;
    private final BiPredicate<String,List<String>> currentAdminAllowed;
    private final Map<String,ThreadChannel> handles=new LinkedHashMap<>();
    public Jda5ReadBackend(Guild guild,BiPredicate<String,List<String>> currentAdminAllowed){
        this.guild=Objects.requireNonNull(guild);this.currentAdminAllowed=Objects.requireNonNull(currentAdminAllowed);
    }
    /** Derive identity from a genuine guild event; no identifiers accepted from
     * model input. The supplied profile is owner configuration only. */
    public static Optional<DiscordReadAdmission.Lease> admit(
            net.dv8tion.jda.api.events.message.MessageReceivedEvent event,
            java.util.function.Supplier<DiscordReadAdmission.Profile> profile,
            BiPredicate<String,List<String>> currentAdminAllowed) {
        if(event==null||!event.isFromGuild()||event.getAuthor().isBot()
                ||event.getMessage().isWebhookMessage()||event.getMember()==null
                ||event.getChannelType()!=net.dv8tion.jda.api.entities.channel.ChannelType.TEXT)
            return Optional.empty();
        Guild guild=event.getGuild();
        var channel=event.getChannel().asTextChannel();
        var scope=new Scope(guild.getId(),event.getAuthor().getId(),channel.getId());
        var backend=new Jda5ReadBackend(guild,currentAdminAllowed);
        return DiscordReadAdmission.admit(scope,profile,backend,authenticated-> {
            var destination=guild.getTextChannelById(authenticated.requesterChannelId());
            return backend.authorized(authenticated)&&destination!=null
                    &&!guild.getPublicRole().hasPermission(destination,Permission.VIEW_CHANNEL)
                    &&guild.getSelfMember().hasPermission(destination,Permission.MESSAGE_SEND);
        });
    }

    private List<String> roles(Member m){
        List<String> out=new ArrayList<>();m.getRoles().forEach(r->{out.add(r.getId());out.add(r.getName());});return out;
    }
    private Member actor(Scope s){return guild.getId().equals(s.guildId())?guild.getMemberById(s.requesterId()):null;}
    private boolean readable(Member actor,GuildChannel channel){
        Permission[] required={Permission.VIEW_CHANNEL,Permission.MESSAGE_HISTORY};
        return actor!=null&&channel!=null&&guild.getId().equals(channel.getGuild().getId())
                &&actor.hasAccess(channel)&&actor.hasPermission(channel,required)
                &&guild.getSelfMember().hasAccess(channel)&&guild.getSelfMember().hasPermission(channel,required);
    }
    @Override public boolean authorized(Scope s){
        Member a=actor(s);var source=guild.getTextChannelById(s.requesterChannelId());
        return a!=null&&!a.getUser().isBot()&&currentAdminAllowed.test(a.getId(),roles(a))&&readable(a,source);
    }
    @Override public boolean supportsForums(){return true;}
    @Override public Optional<Channel> channel(Scope s,String id){
        if(!authorized(s))return Optional.empty();
        GuildChannel c=guild.getForumChannelById(id);
        ChannelKind kind=ChannelKind.FORUM;
        if(c==null){c=guild.getTextChannelById(id);kind=ChannelKind.TEXT;}
        if(!readable(actor(s),c))return Optional.empty();
        return Optional.of(new Channel(guild.getId(),c.getId(),c.getName(),kind));
    }
    private GuildChannel parent(Scope s,String id)throws Denied{
        GuildChannel f=guild.getForumChannelById(id);
        if(f==null)f=guild.getTextChannelById(id);
        if(!authorized(s)||!readable(actor(s),f))throw new Denied();
        return f;
    }
    private boolean readableThread(Scope s,String forum,ThreadChannel t){
        return t!=null&&t.getType()==ChannelType.GUILD_PUBLIC_THREAD
                &&guild.getId().equals(t.getGuild().getId())&&forum.equals(t.getParentChannel().getId())
                &&readable(actor(s),t);
    }
    @Override public Page<Thread> threads(Scope s,String forumId,boolean archived,int limit)throws Exception{
        GuildChannel f=parent(s,forumId);IThreadContainer container=(IThreadContainer)f;
        List<ThreadChannel> source=archived?await(container.retrieveArchivedPublicThreadChannels().takeAsync(limit+1)):container.getThreadChannels();
        if(!authorized(s)||!readable(actor(s),f))throw new Denied();
        List<Thread> out=new ArrayList<>();
        for(ThreadChannel t:source){
            if(out.size()>=limit)break;
            if(!readableThread(s,forumId,t)||t.isArchived()!=archived)continue;
            synchronized(handles){
                handles.put(t.getId(),t);
                while(handles.size()>MAX_THREADS*4)handles.remove(handles.keySet().iterator().next());
            }
            out.add(new Thread(guild.getId(),forumId,t.getId(),t.getName(),t.isArchived(),t.isLocked()));
        }
        // Active cache and bounded archived page may be incomplete.
        return new Page<>(out,true);
    }
    @Override public Page<DiscordReadCapability.Message> history(Scope s,String forumId,String threadId,String before,int limit)throws Exception{
        GuildChannel parent=parent(s,forumId);
        ThreadChannel t=guild.getThreadChannelById(threadId);
        if(t==null)synchronized(handles){t=handles.get(threadId);}
        if(!readableThread(s,forumId,t))throw new Denied();
        List<Message> recent;
        if(!before.isEmpty())recent=await(t.getHistoryBefore(before,limit).submit()).getRetrievedHistory();
        else recent=await(t.getHistory().retrievePast(Math.max(1,limit-1)).submit());
        Map<String,Message> found=new LinkedHashMap<>();
        String starterId="";
        if(before.isEmpty()&&limit>1)try{
            Message start=await(t.retrieveStartMessage().submit());
            if(start!=null){found.put(start.getId(),start);starterId=start.getId();}
        }catch(InterruptedException e){throw e;}catch(Exception ignored){/* starter may have been deleted */}
        if(!authorized(s)||!readable(actor(s),parent)||!readableThread(s,forumId,t))throw new Denied();
        recent.stream().sorted(Comparator.comparing(Message::getTimeCreated).reversed()).forEach(m->found.putIfAbsent(m.getId(),m));
        final String starter=starterId;
        List<DiscordReadCapability.Message> out=found.values().stream().limit(limit)
                .map(m->snapshot(threadId,m,m.getId().equals(starter))).toList();
        return new Page<>(out,true);
    }
    @Override public Page<DiscordReadCapability.Message> textHistory(Scope s,String channelId,String before,int limit)throws Exception{
        TextChannel c=guild.getTextChannelById(channelId);
        if(!authorized(s)||!readable(actor(s),c))throw new Denied();
        List<Message> messages=before.isEmpty()?await(c.getHistory().retrievePast(limit).submit())
                :await(c.getHistoryBefore(before,limit).submit()).getRetrievedHistory();
        if(!authorized(s)||!readable(actor(s),c))throw new Denied();
        return new Page<>(messages.stream().sorted(Comparator.comparing(Message::getTimeCreated).reversed())
                .map(m->snapshot(channelId,m,false)).toList(),messages.size()==limit);
    }
    private DiscordReadCapability.Message snapshot(String channel,Message m,boolean starter){
        return new DiscordReadCapability.Message(channel,m.getId(),m.getAuthor().getId(),
                m.getAuthor().getName(),m.getTimeCreated().toString(),m.getContentRaw(),m.getAttachments().size(),starter);
    }
    @Override public Presence presence(Scope s,Policy p)throws Exception{
        if(!authorized(s))throw new Denied();
        if(!guild.getJDA().getGatewayIntents().contains(GatewayIntent.GUILD_PRESENCES)
                ||!guild.getJDA().getCacheFlags().contains(CacheFlag.ONLINE_STATUS))return new Presence(false,List.of());
        var source=guild.getTextChannelById(s.requesterChannelId());
        List<Admin> candidates=new ArrayList<>();
        for(Member m:guild.getMembers()){
            if(candidates.size()>=MAX_CANDIDATES)break;
            if(m.getUser().isBot()||m.getId().equals(s.requesterId())||!m.hasPermission(source,Permission.VIEW_CHANNEL))continue;
            List<String> roles=roles(m);
            if(!p.eligible(m.getId(),m.getRoles().stream().map(r->r.getId()).toList())||!currentAdminAllowed.test(m.getId(),roles))continue;
            String online=m.getOnlineStatus().name();
            if(Set.of("ONLINE","IDLE").contains(online))candidates.add(new Admin(guild.getId(),m.getId(),m.getEffectiveName(),online,
                    m.getRoles().stream().map(r->r.getId()).toList()));
        }
        return new Presence(true,candidates);
    }
    private static <T>T await(CompletableFuture<T> result)throws Exception{
        try{return result.get(10,TimeUnit.SECONDS);}
        catch(InterruptedException|TimeoutException e){result.cancel(true);throw e;}
    }
}
