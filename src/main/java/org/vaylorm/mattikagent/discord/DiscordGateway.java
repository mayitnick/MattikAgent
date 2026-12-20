package org.vaylorm.mattikagent.discord;

/**
 * Общий интерфейс для шлюзов Discord (DiscordSRV или автономный Standalone JDA).
 */
public interface DiscordGateway {
    void start();
    void shutdown();
    boolean isConnected();
}
