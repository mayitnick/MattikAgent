package org.vaylorm.mattikagent.linked;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.dependencies.jda.api.Permission;
import github.scarsz.discordsrv.dependencies.jda.api.JDA;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Role;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.security.DiscordAccessPolicy;
import java.util.ArrayList;
import java.util.Objects;
import java.util.function.Supplier;

/** No access from the link alone: independently check private configured original
 * channel, current JDA member and current MattikAgent policy. Missing data denies. */
public final class DiscordSrvScopeAccess implements LinkedTaskContinuity.ScopeAccess {
    private final Supplier<AgentConfig> config;
    public DiscordSrvScopeAccess(Supplier<AgentConfig> config) { this.config = Objects.requireNonNull(config); }
    @Override public boolean allowed(DiscordTaskScope scope) {
        try {
            AgentConfig cfg = config.get();
            if (cfg == null || !cfg.isDiscordEnabled() || !cfg.isUseDiscordSrv()
                    || cfg.getChannelIds().isEmpty() || !cfg.getChannelIds().contains(scope.channelId())) return false;
            DiscordSRV plugin = DiscordSRV.getPlugin();
            if (!DiscordSRV.isReady || plugin == null || !plugin.isEnabled() || plugin.getJda() == null) return false;
            if (plugin.getJda().getStatus() != JDA.Status.CONNECTED) return false;
            var guild = plugin.getJda().getGuildById(scope.guildId());
            if (guild == null) return false;
            var channel = guild.getTextChannelById(scope.channelId());
            var member = guild.getMemberById(scope.ownerId());
            if (channel == null || member == null || member.getUser().isBot()) return false;
            if (guild.getPublicRole().hasPermission(channel, Permission.VIEW_CHANNEL)
                    || !member.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY, Permission.MESSAGE_WRITE)) return false;
            var roles = new ArrayList<String>();
            for (Role role : member.getRoles()) { roles.add(role.getId()); roles.add(role.getName()); }
            return DiscordAccessPolicy.isAllowed(cfg.isAllowAllChannelMembers(), scope.ownerId(), roles,
                    cfg.getAllowedUsers(), cfg.getAllowedRoles());
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }
}
