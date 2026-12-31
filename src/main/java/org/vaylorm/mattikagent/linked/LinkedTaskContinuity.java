package org.vaylorm.mattikagent.linked;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Current-process bridge for exact original Discord task scopes. Stores no shared
 * Discord history or credentials. Identity checks may do IO: call off Paper main thread. */
public final class LinkedTaskContinuity {
    @FunctionalInterface public interface ScopeAccess { boolean allowed(DiscordTaskScope scope); }
    private static final int MAX_ACTIVE = 512, MAX_PARKED = 128, MAX_PREVIEW = 6000;
    private final VerifiedAccountLinks links;
    private final ScopeAccess discord;
    private final BooleanSupplier enabled;
    private final LongSupplier nanoTime;
    private final Map<String, Active> active = new LinkedHashMap<>();
    private final Map<String, Route> parked = new LinkedHashMap<>();

    public record Route(String cardId, String engineTaskId, DiscordTaskScope originalScope) {
        public String originalSessionId() { return originalScope.originalSessionId(); }
        public String originalActorKey() { return originalScope.originalActorKey(); }
    }
    public record Progress(Route route, long elapsedSeconds, long currentSliceTokens, long totalTaskTokens,
                           long completedOperations) { }
    public record Terminal(Route route, String stateLabel, String privatePreview, long totalTaskTokens) { }
    private record Active(String cardId, DiscordTaskScope scope, long startedAt,
                          Supplier<String> engineId, LongSupplier sliceTokens, LongSupplier totalTokens,
                          LongSupplier operations) {
        Route route() { return new Route(cardId, safeId(engineId.get()), scope); }
    }

    public LinkedTaskContinuity(VerifiedAccountLinks links, ScopeAccess discord, BooleanSupplier enabled) {
        this(links, discord, enabled, System::nanoTime);
    }
    LinkedTaskContinuity(VerifiedAccountLinks links, ScopeAccess discord, BooleanSupplier enabled, LongSupplier nanoTime) {
        this.links = Objects.requireNonNull(links);
        this.discord = Objects.requireNonNull(discord);
        this.enabled = Objects.requireNonNull(enabled);
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    /** Registration occurs only after authenticated Discord ingress accepted this
     * request. It is not a permission grant. HUD/routing recheck access later. */
    public synchronized boolean track(String cardId, DiscordTaskScope scope, Supplier<String> engineId,
                                      LongSupplier currentSliceTokens, LongSupplier totalTaskTokens) {
        return track(cardId, scope, engineId, currentSliceTokens, totalTaskTokens, () -> 0L);
    }

    public synchronized boolean track(String cardId, DiscordTaskScope scope, Supplier<String> engineId,
                                      LongSupplier currentSliceTokens, LongSupplier totalTaskTokens,
                                      LongSupplier completedOperations) {
        if (!isEnabled() || scope == null || safeId(cardId).isEmpty()
                || active.containsKey(cardId) || active.size() >= MAX_ACTIVE) return false;
        active.put(cardId, new Active(cardId, scope, nanoTime.getAsLong(), Objects.requireNonNull(engineId),
                Objects.requireNonNull(currentSliceTokens), Objects.requireNonNull(totalTaskTokens),
                Objects.requireNonNull(completedOperations)));
        parked.remove(cardId);
        return true;
    }

    public synchronized Optional<Terminal> finish(String cardId, String label, String body, boolean resumable) {
        return finish(cardId,label,body,resumable,-1);
    }
    public synchronized Optional<Terminal> finish(String cardId, String label, String body,
                                                   boolean resumable, long terminalTokens) {
        Active task = active.remove(cardId);
        if (task == null || !isEnabled()) return Optional.empty();
        try {
            Route route = task.route();
            if (resumable && !route.engineTaskId().isEmpty()) {
                parked.put(cardId, route);
                while (parked.size() > MAX_PARKED) parked.remove(parked.keySet().iterator().next());
            }
            return Optional.of(new Terminal(route, plain(label, 100), plain(body, MAX_PREVIEW),
                    Math.max(Math.max(0,terminalTokens), task.totalTokens().getAsLong())));
        } catch (RuntimeException invalid) { return Optional.empty(); }
    }

    /** The caller supplies current Paper permission and rechecks immediately
     * before actual delivery/dispatch. */
    public List<Progress> progressFor(UUID player, boolean minecraftAdmin) {
        if (!minecraftAdmin || !isEnabled()) return List.of();
        String owner = links.discordFor(player).orElse("");
        if (owner.isEmpty()) return List.of();
        List<Active> snapshot;
        synchronized (this) { snapshot = new ArrayList<>(active.values()); }
        List<Progress> result = new ArrayList<>();
        for (Active task : snapshot) {
            if (!owner.equals(task.scope().ownerId()) || !allowed(task.scope())) continue;
            try {
                Route route = task.route();
                long elapsed = TimeUnit.NANOSECONDS.toSeconds(Math.max(0, nanoTime.getAsLong() - task.startedAt()));
                long slice = Math.max(0, task.sliceTokens().getAsLong());
                long total = Math.max(slice, task.totalTokens().getAsLong());
                result.add(new Progress(route, elapsed, slice, total, Math.max(0, task.operations().getAsLong())));
            } catch (RuntimeException invalid) { /* no disclosure on broken metadata */ }
        }
        result.sort(Comparator.comparingLong(Progress::elapsedSeconds).reversed());
        return List.copyOf(result);
    }

    /** Explicit card or engine-task ID, current owner+scope authorization.
     * Ambiguity fails closed; never route implicitly into shared history. */
    public Optional<Route> continuationFor(UUID player, boolean minecraftAdmin, String selectedId) {
        if (!minecraftAdmin || !isEnabled() || safeId(selectedId).isEmpty()) return Optional.empty();
        String owner = links.discordFor(player).orElse("");
        if (owner.isEmpty()) return Optional.empty();
        List<Route> candidates = new ArrayList<>();
        synchronized (this) {
            for (Active task : active.values()) {
                if (!owner.equals(task.scope().ownerId())) continue;
                try { candidates.add(task.route()); } catch (RuntimeException ignored) { }
            }
            for (Route route : parked.values()) if (owner.equals(route.originalScope().ownerId())) candidates.add(route);
        }
        var matched = candidates.stream().filter(r -> !r.engineTaskId().isEmpty()
                && (selectedId.equals(r.cardId()) || selectedId.equals(r.engineTaskId()))).distinct().toList();
        return matched.size() == 1 && allowed(matched.getFirst().originalScope())
                ? Optional.of(matched.getFirst()) : Optional.empty();
    }

    /** Cross-entry-point resume is only for a parked route in this process;
     * active requests still belong to their original task controls. */
    public Optional<Route> parkedFor(UUID player, boolean minecraftAdmin, String id) {
        if (!minecraftAdmin || !isEnabled() || safeId(id).isEmpty()) return Optional.empty();
        String owner = links.discordFor(player).orElse("");
        if (owner.isEmpty()) return Optional.empty();
        List<Route> matches;
        synchronized (this) {
            matches = parked.values().stream().filter(r -> owner.equals(r.originalScope().ownerId())
                    && (id.equals(r.cardId()) || id.equals(r.engineTaskId()))).distinct().toList();
        }
        return matches.size() == 1 && allowed(matches.getFirst().originalScope())
                ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    public synchronized boolean claimParked(Route route) {
        return route != null && parked.remove(route.cardId(), route);
    }
    public synchronized void restoreParked(Route route) {
        if (route != null && isEnabled() && !active.containsKey(route.cardId())) {
            parked.putIfAbsent(route.cardId(),route);
            while (parked.size() > MAX_PARKED) parked.remove(parked.keySet().iterator().next());
        }
    }

    public Optional<UUID> recipient(Terminal terminal) {
        if (terminal == null || !isEnabled() || !allowed(terminal.route().originalScope())) return Optional.empty();
        return links.playerFor(terminal.route().originalScope().ownerId());
    }

    public boolean authorized(UUID player, boolean minecraftAdmin, Route route) {
        return route != null && minecraftAdmin && isEnabled()
                && links.discordFor(player).filter(route.originalScope().ownerId()::equals).isPresent()
                && allowed(route.originalScope());
    }

    public synchronized boolean hasActive() { return !active.isEmpty(); }
    public synchronized boolean stillActive(Route route) {
        if (route == null) return false;
        Active task = active.get(route.cardId());
        return task != null && task.scope().equals(route.originalScope());
    }
    public synchronized void clear() { active.clear(); parked.clear(); }

    private boolean isEnabled() {
        try { return enabled.getAsBoolean(); } catch (RuntimeException | LinkageError unavailable) { return false; }
    }
    private boolean allowed(DiscordTaskScope scope) {
        try { return discord.allowed(scope); } catch (RuntimeException | LinkageError unavailable) { return false; }
    }
    private static String safeId(String id) {
        return id != null && id.matches("[a-zA-Z0-9_-]{1,128}") ? id : "";
    }
    private static String plain(String value, int cap) {
        String s = Objects.toString(value, "").replace("\r", "").replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        if (s.length() <= cap) return s;
        int n = cap - 32;
        if (Character.isHighSurrogate(s.charAt(n - 1))) n--;
        return s.substring(0,n) + "\n[Full result in original Discord]";
    }
}
