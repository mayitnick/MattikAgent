package org.vaylorm.mattikagent.discord.publish;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class PublishApprovals {
    record Origin(String guild, String channel, String user) {}
    record Draft(Origin origin, String destination, String json, Object policy, long expiresAt) {}

    private final Map<String, Draft> pending = new HashMap<>();
    private final java.util.Set<String> ready = new java.util.HashSet<>();
    private final Clock clock;
    private static final long TTL_MS = Duration.ofMinutes(5).toMillis();
    private boolean closed;

    PublishApprovals(Clock clock) { this.clock = clock; }

    synchronized String stage(Origin origin, String destination, String normalizedJson, Object policy) {
        if (closed) return null;
        long now = clock.millis();
        pending.values().removeIf(d -> now >= d.expiresAt() || policy != d.policy());
        ready.retainAll(pending.keySet());
        if (pending.size() >= 32 || pending.values().stream().anyMatch(d -> d.origin().equals(origin))) return null;
        String token = UUID.randomUUID().toString().replace("-", "");
        pending.put(token, new Draft(origin, destination, normalizedJson, policy, now + TTL_MS));
        return token;
    }

    synchronized void ready(String token) {
        if (!closed && pending.containsKey(token)) ready.add(token);
    }

    synchronized void discard(String token) {
        ready.remove(token);
        pending.remove(token);
    }

    synchronized Draft consume(String token, Origin actor, Object policy) {
        Draft draft = pending.get(token);
        if (draft == null || !draft.origin().equals(actor) || !ready.contains(token)) return null;
        discard(token);
        return !closed && draft.policy() == policy && clock.millis() < draft.expiresAt() ? draft : null;
    }

    synchronized boolean valid(Draft draft, Object currentPolicy) {
        return !closed && draft.policy() == currentPolicy && clock.millis() < draft.expiresAt();
    }

    synchronized void close() {
        closed = true;
        ready.clear();
        pending.clear();
    }
}
