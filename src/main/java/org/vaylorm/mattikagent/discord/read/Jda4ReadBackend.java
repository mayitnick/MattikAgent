package org.vaylorm.mattikagent.discord.read;

import github.scarsz.discordsrv.dependencies.jda.api.Permission;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Guild;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Member;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import github.scarsz.discordsrv.dependencies.jda.api.requests.GatewayIntent;
import github.scarsz.discordsrv.dependencies.jda.api.utils.cache.CacheFlag;
import java.util.*;
import java.util.function.BiPredicate;
import static org.vaylorm.mattikagent.discord.read.DiscordReadCapability.*;
import org.vaylorm.mattikagent.discord.read.DiscordReadCapability.Thread;
import java.util.concurrent.*;

/** DiscordSRV 1.30.5 shades JDA4, which has no forum or thread classes.
 * Fail closed for those methods; never extract a bot token or bypass the library. */
public final class Jda4ReadBackend implements Backend {
    private final Guild guild;
    private final BiPredicate<String,List<String>> currentAdminAllowed;
    public Jda4ReadBackend(Guild guild,BiPredicate<String,List<String>> currentAdminAllowed){
        this.guild=Objects.requireNonNull(guild);this.currentAdminAllowed=Objects.requireNonNull(currentAdminAllowed);
    }
    /** Derive identity from a genuine guild event; no identifiers accepted from
     * model input. The supplied profile is owner configuration only. */
    public static Optional<DiscordReadAdmission.Lease> admit(
            github.scarsz.discordsrv.dependencies.jda.api.events.message.MessageReceivedEvent event,
            java.util.function.Supplier<DiscordReadAdmission.Profile> profile,
            BiPredicate<String,List<String>> currentAdminAllowed) {
        if(event==null||!event.isFromGuild()||event.getAuthor().isBot()
                ||event.getMessage().isWebhookMessage()||event.getMember()==null
                ||event.getChannelType()!=github.scarsz.discordsrv.dependencies.jda.api.entities.ChannelType.TEXT)
            return Optional.empty();
        Guild guild=event.getGuild();
        var channel=event.getTextChannel();
        var scope=new Scope(guild.getId(),event.getAuthor().getId(),channel.getId());
        var backend=new Jda4ReadBackend(guild,currentAdminAllowed);
        return DiscordReadAdmission.admit(scope,profile,backend,authenticated-> {
            var destination=guild.getTextChannelById(authenticated.requesterChannelId());
            return backend.authorized(authenticated)&&destination!=null
                    &&!guild.getPublicRole().hasPermission(destination,Permission.VIEW_CHANNEL)
                    &&guild.getSelfMember().hasPermission(destination,Permission.MESSAGE_WRITE);
        });
    }

    private List<String> roles(Member m){
        List<String> list=new ArrayList<>();m.getRoles().forEach(r->{list.add(r.getId());list.add(r.getName());});return list;
    }
    private Member actor(Scope s){return guild.getId().equals(s.guildId())?guild.getMemberById(s.requesterId()):null;}
    private boolean readable(Member actor,TextChannel channel){
        Permission[] required={Permission.VIEW_CHANNEL,Permission.MESSAGE_HISTORY};
        return actor!=null&&channel!=null&&guild.getId().equals(channel.getGuild().getId())
                &&actor.hasPermission(channel,required)&&guild.getSelfMember().hasPermission(channel,required);
    }
    @Override public boolean authorized(Scope s){
        Member a=actor(s);
        return a!=null&&!a.getUser().isBot()&&currentAdminAllowed.test(a.getId(),roles(a))
                &&readable(a,guild.getTextChannelById(s.requesterChannelId()));
    }
    @Override public boolean supportsForums(){return false;}
    @Override public Optional<Channel> channel(Scope s,String id){
        if(!authorized(s))return Optional.empty();
        TextChannel c=guild.getTextChannelById(id);
        return readable(actor(s),c)?Optional.of(new Channel(guild.getId(),c.getId(),c.getName(),ChannelKind.TEXT)):Optional.empty();
    }
    @Override public Page<Thread> threads(Scope s,String id,boolean archived,int limit)throws Exception{throw new Denied();}
    @Override public Page<Message> history(Scope s,String forum,String thread,String before,int limit)throws Exception{throw new Denied();}
    @Override public Page<Message> textHistory(Scope s,String channelId,String before,int limit)throws Exception{
        TextChannel c=guild.getTextChannelById(channelId);
        if(!authorized(s)||!readable(actor(s),c))throw new Denied();
        List<github.scarsz.discordsrv.dependencies.jda.api.entities.Message> messages=before.isEmpty()
                ?await(c.getHistory().retrievePast(limit).submit()):await(c.getHistoryBefore(before,limit).submit()).getRetrievedHistory();
        if(!authorized(s)||!readable(actor(s),c))throw new Denied();
        return new Page<>(messages.stream().sorted(Comparator.comparing(
                github.scarsz.discordsrv.dependencies.jda.api.entities.Message::getTimeCreated).reversed())
                .map(m->new Message(channelId,m.getId(),m.getAuthor().getId(),m.getAuthor().getName(),
                        m.getTimeCreated().toString(),m.getContentRaw(),m.getAttachments().size(),false)).toList(),messages.size()==limit);
    }
    private static <T>T await(CompletableFuture<T> result)throws Exception{
        try{return result.get(10,TimeUnit.SECONDS);}
        catch(InterruptedException|TimeoutException e){result.cancel(true);throw e;}
    }
    @Override public Presence presence(Scope s,Policy p)throws Exception{
        if(!authorized(s))throw new Denied();
        if(!guild.getJDA().getGatewayIntents().contains(GatewayIntent.GUILD_PRESENCES)
                ||!guild.getJDA().getCacheFlags().contains(CacheFlag.ONLINE_STATUS))return new Presence(false,List.of());
        TextChannel source=guild.getTextChannelById(s.requesterChannelId());
        List<Admin> candidates=new ArrayList<>();
        for(Member m:guild.getMembers()){
            if(candidates.size()>=MAX_CANDIDATES)break;
            if(m.getUser().isBot()||m.getId().equals(s.requesterId())||!m.hasPermission(source,Permission.VIEW_CHANNEL))continue;
            List<String> ids=m.getRoles().stream().map(r->r.getId()).toList();
            if(!p.eligible(m.getId(),ids)||!currentAdminAllowed.test(m.getId(),roles(m)))continue;
            String online=m.getOnlineStatus().name();
            if(Set.of("ONLINE","IDLE").contains(online))candidates.add(new Admin(guild.getId(),m.getId(),m.getEffectiveName(),online,ids));
        }
        return new Presence(true,candidates);
    }
}
