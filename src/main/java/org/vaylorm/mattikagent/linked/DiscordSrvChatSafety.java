package org.vaylorm.mattikagent.linked;

import github.scarsz.discordsrv.DiscordSRV;
import org.bukkit.plugin.Plugin;

/** Only permit the known DiscordSRV modern chat relay configuration. */
public final class DiscordSrvChatSafety {
    private DiscordSrvChatSafety() {}
    public static boolean safe(Plugin plugin) {
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("DiscordSRV")) return true;
            return DiscordSRV.isReady
                    && DiscordSRV.config().getBooleanElse("UseModernPaperChatEvent", false)
                    && DiscordSRV.config().getBooleanElse("RespectChatPlugins", false);
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }
}
