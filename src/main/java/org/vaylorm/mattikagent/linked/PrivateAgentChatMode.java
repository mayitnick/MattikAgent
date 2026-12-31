package org.vaylorm.mattikagent.linked;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Explicit per-login opt-in. Generation prevents stale queued captures after
 * off/on or relog. Disabled users ordinary messages remain untouched. */
public final class PrivateAgentChatMode {
    private final ConcurrentHashMap<UUID, Long> generations = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong sequence = new java.util.concurrent.atomic.AtomicLong();

    public boolean enable(UUID player, boolean admin) {
        if (!admin || player == null) return false;
        generations.put(player, sequence.incrementAndGet());
        return true;
    }
    public boolean active(UUID player) { return generation(player) != 0; }
    public long generation(UUID player) { return player == null ? 0L : generations.getOrDefault(player, 0L); }
    public void disable(UUID player) { if (player != null) generations.remove(player); }
    public void clear() { generations.clear(); }

    /** Called with current permission on main thread, after the private event
     * was cancelled. Revocation/stale generation means drop, not broadcast. */
    public boolean authorize(UUID player, long capturedGeneration, boolean currentAdmin) {
        if (!currentAdmin) {
            disable(player);
            return false;
        }
        return capturedGeneration != 0 && generation(player) == capturedGeneration;
    }
}
