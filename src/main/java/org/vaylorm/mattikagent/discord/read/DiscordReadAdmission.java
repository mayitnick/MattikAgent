package org.vaylorm.mattikagent.discord.read;

import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import java.util.*;
import java.util.function.Supplier;

import static org.vaylorm.mattikagent.discord.read.DiscordReadCapability.*;

/**
 * Admission seam for an isolated Discord evidence task. This is intentionally not
 * an ordinary AgentEngine/shared dialogue registry: persisted responses or tool
 * traces would cross actor/ACL boundaries. A future host must check authorized()
 * immediately before using evidence in a provider request or output and retire
 * the task without publishing evidence if authorization changes.
 */
public final class DiscordReadAdmission {
    private DiscordReadAdmission() {}

    /** Owner-created snapshot, never read from model input. The destination is
     * the authenticated origin, not a model-selected channel. A cross-channel
     * pair is an explicit owner's consent to release source evidence there. */
    public record Profile(boolean enabled, boolean llmDisclosureAllowed, boolean mentionEnabled,
                          Policy policy, Map<String,Set<String>> releasePairs) {
        public Profile {
            Objects.requireNonNull(policy);
            Map<String,Set<String>> copy=new HashMap<>();
            if(releasePairs!=null) releasePairs.forEach((destination,sources)->{
                if(!policy.requesterChannelIds().contains(destination)||sources==null
                        ||!policy.readableChannelIds().containsAll(sources))
                    throw new IllegalArgumentException("Invalid destination/source release pair");
                copy.put(destination,Set.copyOf(sources));
            });
            releasePairs=Map.copyOf(copy);
        }
        Set<String> sourcesFor(String origin){
            Set<String> out=new HashSet<>(releasePairs.getOrDefault(origin,Set.of()));
            if(policy.readableChannelIds().contains(origin))out.add(origin);
            return Set.copyOf(out);
        }
    }

    /** Ingress adapter must check current destination visibility and bot send
     * permission; default denial protects public channels and unknown ACLs. */
    @FunctionalInterface public interface DestinationGate {
        boolean privateAuthorizedDestination(Scope authenticatedScope);
    }

    public static Optional<Lease> admit(Scope authenticatedScope, Supplier<Profile> currentProfile,
                                        Backend authenticatedBackend, DestinationGate destinationGate) {
        try {
            Profile profile=Objects.requireNonNull(currentProfile.get());
            Lease lease=new Lease(authenticatedScope,profile,currentProfile,authenticatedBackend,destinationGate);
            return lease.authorized()?Optional.of(lease):Optional.empty();
        }catch(RuntimeException ignored){return Optional.empty();}
    }

    /** Text parser only. Host must separately authenticate message/member and
     * enforce enabled origin before admission; this parser never grants rights. */
    public static Optional<String> mentionTask(String raw,String botId,boolean actualBotMention,Profile profile){
        if(!actualBotMention||profile==null||!profile.enabled()||!profile.mentionEnabled()
                ||botId==null||!botId.matches("[0-9]{17,20}")||raw==null)return Optional.empty();
        String text=raw.strip();
        String normal="<@"+botId+">", nick="<@!"+botId+">";
        String prefix=text.startsWith(normal)?normal:text.startsWith(nick)?nick:"";
        if(prefix.isEmpty()||text.length()==prefix.length()||!Character.isWhitespace(text.charAt(prefix.length())))
            return Optional.empty();
        String task=text.substring(prefix.length()).strip();
        return task.isEmpty()||task.length()>2000||task.startsWith("!")||task.startsWith("/")?Optional.empty():Optional.of(task);
    }

    /** Never persist a Lease, backend, or prior messages. Retire on cancellation
     * and reconstruct from fresh authenticated ingress for every new evidence run. */
    public static final class Lease implements AutoCloseable {
        private final Scope scope;
        private final Profile profile;
        private final Supplier<Profile> current;
        private final Backend backend;
        private final DestinationGate destination;
        private final Set<String> sources;
        private final ToolRegistry view;
        private volatile boolean retired;
        private Lease(Scope scope,Profile profile,Supplier<Profile> current,Backend backend,DestinationGate destination){
            this.scope=Objects.requireNonNull(scope);this.profile=profile;this.current=current;
            this.backend=Objects.requireNonNull(backend);this.destination=Objects.requireNonNull(destination);
            sources=profile.sourcesFor(scope.requesterChannelId());
            Policy p=profile.policy();
            Policy restricted=new Policy(p.guildId(),Set.of(scope.requesterChannelId()),sources,
                    p.presenceEnabled(),p.escalationUsers(),p.escalationRoles());
            ToolRegistry isolated=new ToolRegistry();
            for(AgentTool tool:new DiscordReadCapability(scope,restricted,backend).tools()){
                if(tool.getName().equals(PRESENCE)&&!restricted.presenceEnabled())continue;
                isolated.register(guarded(tool));
            }
            // Discovery is demand-loaded even when the ordinary agent runs Tiger.
            view=isolated.economyView();
        }
        public synchronized boolean authorized(){
            if(retired)return false;
            boolean valid=check();
            if(!valid)retired=true; // Never revive evidence after any denial.
            return valid;
        }
        private boolean check(){
            try {
                if(retired||!profile.enabled()||!profile.llmDisclosureAllowed()||!profile.equals(current.get())
                        ||sources.isEmpty()||!profile.policy().guildId().equals(scope.guildId())
                        ||!profile.policy().requesterChannelIds().contains(scope.requesterChannelId())
                        ||!destination.privateAuthorizedDestination(scope)||!backend.authorized(scope))
                    return false;
                for(String id:sources) {
                    var c=backend.channel(scope,id);
                    if(c.isEmpty()||!id.equals(c.get().id())||!scope.guildId().equals(c.get().guildId()))return false;
                }
                return !retired&&profile.equals(current.get())&&destination.privateAuthorizedDestination(scope)&&backend.authorized(scope);
            }catch(RuntimeException ignored){return false;}
        }
        public Optional<ToolRegistry> registry(){
            return authorized()?Optional.of(view):Optional.empty();
        }
        private AgentTool guarded(AgentTool delegate){
            return new AgentTool(){
                public String getName(){return delegate.getName();}
                public String getDescription(){return delegate.getDescription();}
                public JsonObject getParametersSchema(){return delegate.getParametersSchema();}
                public JsonObject execute(JsonObject arguments)throws Exception{
                    if(!authorized())return denied();
                    JsonObject result=delegate.execute(arguments);
                    return authorized()?result:denied();
                }
            };
        }
        private static JsonObject denied(){
            JsonObject response=new JsonObject();response.addProperty("success",false);
            response.addProperty("error_code","READ_AUTHORIZATION_REVOKED");return response;
        }
        @Override public synchronized void close(){retired=true;}
    }
}
