package org.vaylorm.mattikagent.linked;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.objects.managers.AccountLinkManager;
import java.util.UUID;

/** DiscordSRV 1.30.5 public API. May do DB I/O; call off the Paper main thread. */
public final class DiscordSrvLinkDirectory implements VerifiedAccountLinks.Directory {
    private static AccountLinkManager links() {
        DiscordSRV plugin = DiscordSRV.getPlugin();
        return DiscordSRV.isReady && plugin != null && plugin.isEnabled()
                ? plugin.getAccountLinkManager() : null;
    }
    @Override public String discordFor(UUID player) {
        AccountLinkManager manager = links();
        return manager == null ? null : manager.getDiscordIdBypassCache(player);
    }
    @Override public UUID playerFor(String discord) {
        AccountLinkManager manager = links();
        return manager == null ? null : manager.getUuidBypassCache(discord);
    }
}
