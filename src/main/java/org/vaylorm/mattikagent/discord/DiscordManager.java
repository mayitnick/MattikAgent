package org.vaylorm.mattikagent.discord;

import org.bukkit.Bukkit;
import org.vaylorm.mattikagent.MattikAgentPlugin;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.util.logging.Logger;

/**
 * Менеджер шлюзов Discord: выбирает между нативным DiscordSRV либо Standalone JDA.
 */
public class DiscordManager {

    private final MattikAgentPlugin plugin;
    private final AgentConfig config;
    private final AgentEngine agentEngine;
    private final SecurityManager securityManager;
    private final TokenQuotaManager quotaManager;
    private final Logger logger;

    private DiscordGateway activeGateway;

    public DiscordManager(MattikAgentPlugin plugin, AgentConfig config, AgentEngine agentEngine, SecurityManager securityManager, TokenQuotaManager quotaManager, Logger logger) {
        this.plugin = plugin;
        this.config = config;
        this.agentEngine = agentEngine;
        this.securityManager = securityManager;
        this.quotaManager = quotaManager;
        this.logger = logger;
    }

    public synchronized void start() {
        if (!config.isDiscordEnabled()) {
            logger.info("[DiscordManager] Модуль Discord отключен в конфигурации.");
            return;
        }

        if (activeGateway != null) {
            logger.info("[DiscordManager] Шлюз Discord уже инициализирован.");
            return;
        }

        // 1. Проверяем наличие DiscordSRV
        if (config.isUseDiscordSrv() && Bukkit.getPluginManager().isPluginEnabled("DiscordSRV")) {
            logger.info("✔ [DiscordManager] Обнаружен активный плагин DiscordSRV! Используем нативный шлюз DiscordSRVGateway...");
            activeGateway = new DiscordSRVGateway(plugin, agentEngine, config, securityManager, quotaManager, logger);
            activeGateway.start();
            return;
        }

        // 2. Иначе проверяем прямой токен в config.yml
        String token = config.getDiscordToken();
        if (token != null && !token.isBlank() && !token.contains("YOUR_DISCORD_BOT_TOKEN")) {
            logger.info("✔ [DiscordManager] Запуск автономного Standalone JDA клиента...");
            activeGateway = new StandaloneJDAGateway(agentEngine, config, securityManager, quotaManager, logger);
            activeGateway.start();
            return;
        }

        logger.warning("⚠ [DiscordManager] DiscordSRV не найден и токен Discord не настроен в config.yml. Модуль Discord не может запуститься.");
    }

    public void shutdown() {
        if (activeGateway != null) {
            activeGateway.shutdown();
            activeGateway = null;
        }
    }

    public String resumeLinked(org.vaylorm.mattikagent.linked.LinkedTaskContinuity.Route route,String feedback) {
        if (!(activeGateway instanceof DiscordSRVGateway gateway)) return "Продолжение через DiscordSRV недоступно.";
        return gateway.resumeLinked(route,feedback);
    }

    public boolean isConnected() {
        return activeGateway != null && activeGateway.isConnected();
    }
}
