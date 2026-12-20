package org.vaylorm.mattikagent.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.requests.GatewayIntent;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.SecurityManager;

import java.util.logging.Logger;

/**
 * Автономный шлюз JDA 5 (используется, если на сервере нет DiscordSRV).
 */
public class StandaloneJDAGateway implements DiscordGateway {

    private final AgentEngine agentEngine;
    private final AgentConfig config;
    private final SecurityManager securityManager;
    private final TokenQuotaManager quotaManager;
    private final Logger logger;
    private JDA jda;
    private DiscordMessageListener listener;

    public StandaloneJDAGateway(AgentEngine agentEngine, AgentConfig config, SecurityManager securityManager, TokenQuotaManager quotaManager, Logger logger) {
        this.agentEngine = agentEngine;
        this.config = config;
        this.securityManager = securityManager;
        this.quotaManager = quotaManager;
        this.logger = logger;
    }

    @Override
    public void start() {
        try {
            listener = new DiscordMessageListener(agentEngine, config, securityManager, quotaManager, logger);
            jda = JDABuilder.createDefault(config.getDiscordToken())
                    .enableIntents(GatewayIntent.MESSAGE_CONTENT, GatewayIntent.GUILD_MESSAGES)
                    .addEventListeners(listener)
                    .build();
            logger.info("✔ [StandaloneJDAGateway] JDA 5 запущен и подключается к Discord Gateway...");
        } catch (Exception e) {
            if (listener != null) {
                listener.shutdown();
                listener = null;
            }
            logger.severe("[StandaloneJDAGateway] Ошибка запуска JDA: " + e.getMessage());
        }
    }

    @Override
    public void shutdown() {
        if (listener != null) {
            listener.shutdown();
            listener = null;
        }
        if (jda != null) {
            try {
                jda.shutdown();
                logger.info("[StandaloneJDAGateway] JDA успешно остановлен.");
            } catch (Exception e) {
                logger.warning("[StandaloneJDAGateway] Ошибка при отключении JDA: " + e.getMessage());
            }
        }
    }

    @Override
    public boolean isConnected() {
        return jda != null && jda.getStatus() == JDA.Status.CONNECTED;
    }
}
