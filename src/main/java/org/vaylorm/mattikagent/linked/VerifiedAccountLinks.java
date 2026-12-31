package org.vaylorm.mattikagent.linked;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Require reciprocal current mappings. Never infer identity from display names. */
public final class VerifiedAccountLinks {
    public interface Directory {
        String discordFor(UUID player);
        UUID playerFor(String discord);
    }
    private final Directory directory;
    public VerifiedAccountLinks(Directory directory) { this.directory = Objects.requireNonNull(directory); }

    public Optional<String> discordFor(UUID player) {
        if (player == null) return Optional.empty();
        try {
            String id = directory.discordFor(player);
            return valid(id) && player.equals(directory.playerFor(id)) ? Optional.of(id) : Optional.empty();
        } catch (RuntimeException | LinkageError unavailable) { return Optional.empty(); }
    }

    public Optional<UUID> playerFor(String discord) {
        if (!valid(discord)) return Optional.empty();
        try {
            UUID id = directory.playerFor(discord);
            return id != null && discord.equals(directory.discordFor(id)) ? Optional.of(id) : Optional.empty();
        } catch (RuntimeException | LinkageError unavailable) { return Optional.empty(); }
    }

    private static boolean valid(String id) { return id != null && id.matches("[1-9][0-9]{0,19}"); }
}
