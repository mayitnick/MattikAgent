package org.vaylorm.mattikagent.linked;

/** Immutable original ingress scope. An account link never rewrites ownership. */
public record DiscordTaskScope(String guildId, String channelId, String ownerId) {
    public DiscordTaskScope {
        requireSnowflake(guildId);
        requireSnowflake(channelId);
        requireSnowflake(ownerId);
    }
    private static void requireSnowflake(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,19}"))
            throw new IllegalArgumentException("Expected a Discord snowflake.");
    }
    public String originalSessionId() { return "discord_" + channelId; }
    public String originalActorKey() { return "discord:" + ownerId; }
}
