package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonArray;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * App-owned turn metadata lives in the persisted user message but is never sent as an
 * unknown provider property. Existing sessions without metadata retain unknown dates.
 */
public record DialogueTurn(Instant acceptedAt, String actorKey, String sourceMessageId) {
    private static final Gson JSON = new Gson();
    private static final String METADATA = "_mattik_turn_v1";
    private static final int MAX_HISTORY_CHARS = 32_000;
    private static final int MAX_HISTORY_MESSAGES = 48;
    private static final int MAX_STORED_PART = 8_000;
    static final int ADAPTIVE_MAX_CHARS = 8_000_000;
    static final int ADAPTIVE_MAX_MESSAGES = 2048;
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX");

    public DialogueTurn {
        Objects.requireNonNull(acceptedAt, "acceptedAt");
        actorKey = actorKey == null ? "" : actorKey;
        sourceMessageId = sourceMessageId == null ? "" : sourceMessageId;
    }

    JsonObject attach(JsonObject message, List<JsonObject> history) {
        JsonObject metadata = new JsonObject();
        metadata.addProperty("accepted_at", acceptedAt.toString());
        if (!actorKey.isEmpty()) metadata.addProperty("actor", actorKey);
        if (!sourceMessageId.isEmpty()) metadata.addProperty("source_message", sourceMessageId);
        Instant previous = null;
        Instant previousActor = null;
        boolean encounteredUser = false;
        int previousActorTurn = Integer.MAX_VALUE;
        int unknownActorTurn = Integer.MAX_VALUE;
        int index = 0;
        for (JsonObject item : history) {
            index++;
            if (!"user".equals(string(item, "role"))) continue;
            encounteredUser = true;
            if (!item.has(METADATA) || !item.get(METADATA).isJsonObject()) {
                unknownActorTurn = index;
                continue;
            }
            JsonObject info = item.getAsJsonObject(METADATA);
            Instant at = instant(info, "accepted_at");
            // Do not skip a most recent unknown or future date in favor of a convenient older one.
            previous = at;
            if (!actorKey.isEmpty() && actorKey.equals(string(info, "actor"))) {
                previousActor = at;
                previousActorTurn = index;
            }
        }
        // The last user item might be legacy/unknown; its date cannot come from an earlier item.
        for (int i = history.size() - 1; i >= 0; i--) {
            JsonObject item = history.get(i);
            if ("user".equals(string(item, "role"))) {
                if (!item.has(METADATA) || !item.get(METADATA).isJsonObject()) previous = null;
                break;
            }
        }
        if (previous != null) metadata.addProperty("previous_thread_at", previous.toString());
        if (previousActor != null && (unknownActorTurn == Integer.MAX_VALUE || unknownActorTurn < previousActorTurn)) {
            metadata.addProperty("previous_actor_at", previousActor.toString());
        }
        metadata.addProperty("had_previous_turn", encounteredUser);
        message.add(METADATA, metadata);
        return message;
    }

    static JsonObject providerView(JsonObject source, ZoneId zone) {
        JsonObject safe = source.deepCopy();
        var element = safe.remove(METADATA);
        if (element == null || !element.isJsonObject() || !"user".equals(string(safe, "role"))) return safe;
        JsonObject meta = element.getAsJsonObject();
        Instant accepted = instant(meta, "accepted_at");
        if (accepted == null) return safe;
        boolean old = meta.has("had_previous_turn") && meta.get("had_previous_turn").isJsonPrimitive()
                && meta.get("had_previous_turn").getAsBoolean();
        Instant lastThread = instant(meta, "previous_thread_at");
        Instant lastActor = instant(meta, "previous_actor_at");
        ZonedDateTime local = accepted.atZone(zone);
        String header = "[Время приёма сервером: " + LOCAL_TIME.format(local) + " (" + zone + ")"
                + "; предыдущий запрос в этом диалоге: " + relative(lastThread, accepted, zone, old ? "время неизвестно" : "нет данных")
                + "; предыдущий запрос этого автора в этом диалоге: " + relative(lastActor, accepted, zone, "нет надёжной отметки") + "]";
        safe.addProperty("content", header + "\n" + string(safe, "content"));
        return safe;
    }

    static List<JsonObject> providerHistory(List<JsonObject> source, ZoneId zone, int configuredMaxMessages) {
        int max = Math.min(MAX_HISTORY_MESSAGES, Math.max(2, configuredMaxMessages));
        List<JsonObject> snapshot = new ArrayList<>(source);
        List<JsonObject> reversed = new ArrayList<>();
        int used = 0;
        for (int i = snapshot.size() - 1; i >= 0 && reversed.size() < max; i--) {
            JsonObject item = snapshot.get(i);
            String role = string(item, "role");
            if (!("user".equals(role) || "assistant".equals(role))) continue;
            String content = string(item, "content");
            if (content.isBlank()) continue;
            JsonObject clipped = item.deepCopy();
            if (content.length() > MAX_STORED_PART) {
                int end = Character.isHighSurrogate(content.charAt(MAX_STORED_PART - 1))
                        ? MAX_STORED_PART - 1 : MAX_STORED_PART;
                clipped.addProperty("content", content.substring(0, end) + "\n[…история сокращена…]");
            }
            JsonObject msg = providerView(clipped, zone);
            used += string(msg, "content").length();
            if (used > MAX_HISTORY_CHARS) break;
            reversed.add(msg);
        }
        // Do not expose an answer from a turn whose question fell outside the bounded window.
        while (!reversed.isEmpty() && !"user".equals(string(reversed.getLast(), "role"))) reversed.removeLast();
        return new ArrayList<>(reversed.reversed());
    }

    /** A lightweight wire view only. Keep the latest complete exchange even
     * for a short response such as "1" or "continue"; durable history and
     * ProjectContextLedger remain the source of older goals and corrections. */
    static List<JsonObject> economyProviderHistory(List<JsonObject> source, ZoneId zone,
                                                    int configuredMaxMessages) {
        final int max = Math.min(8, Math.max(2, configuredMaxMessages));
        final int budget = 12_000;
        List<JsonObject> result = new ArrayList<>();
        int used = 0;
        for (int i = source.size() - 1; i > 0 && result.size() + 2 <= max;) {
            JsonObject assistant = source.get(i--);
            if (!"assistant".equals(string(assistant, "role"))) continue;
            JsonObject user = source.get(i);
            if (!"user".equals(string(user, "role"))) continue;
            i--;
            boolean latest = result.isEmpty();
            JsonObject u = clippedProviderView(user, zone, latest ? 4_000 : 1_600);
            JsonObject a = clippedProviderView(assistant, zone, latest ? 6_000 : 2_000);
            int pairChars = JSON.toJson(u).length() + JSON.toJson(a).length() + 2;
            if (used + pairChars > budget) {
                if (!latest) break;
                // Escaped JSON (e.g. code, quotes) can exceed its raw text size.
                // Keep both sides, not an orphan answer or the empty history.
                for (int cap = 2500; cap >= 500 && used + pairChars > budget; cap /= 2) {
                    u = clippedProviderView(user, zone, cap);
                    a = clippedProviderView(assistant, zone, cap);
                    pairChars = JSON.toJson(u).length() + JSON.toJson(a).length() + 2;
                }
                if (used + pairChars > budget) break;
            }
            used += pairChars;
            result.add(a);
            result.add(u);
        }
        return new ArrayList<>(result.reversed());
    }

    private static JsonObject clippedProviderView(JsonObject source, ZoneId zone, int limit) {
        JsonObject copy = source.deepCopy();
        String content = string(copy, "content");
        if (content.length() > limit) {
            // Options and the opening task are often at the beginning, chosen
            // values/final outcomes at the end. Clearly label an omitted middle.
            String marker = "\n[... historical excerpt: middle omitted ...]\n";
            int first = Math.max(1, (limit - marker.length()) * 2 / 3);
            int tail = Math.max(1, limit - marker.length() - first);
            if (Character.isHighSurrogate(content.charAt(first - 1))) first--;
            int last = content.length() - tail;
            if (Character.isLowSurrogate(content.charAt(last))) last++;
            copy.addProperty("content", content.substring(0, first) + marker + content.substring(last));
        }
        return providerView(copy, zone);
    }

    /** Full recent user/assistant pairs when a Tiger token window was verified.
     * Budgets are approximate provider tokens and an independent hard storage safety cap.
     * No partial messages, clipped content or orphan answers are introduced. */
    static List<JsonObject> adaptiveProviderHistory(List<JsonObject> source, ZoneId zone,
                                                    long availableTokens, long availableChars) {
        List<JsonObject> reversed = new ArrayList<>();
        long tokens = 0, chars = 0;
        for (int i = source.size() - 1; i > 0 && reversed.size() + 2 <= ADAPTIVE_MAX_MESSAGES; ) {
            JsonObject assistant = source.get(i--);
            if (!"assistant".equals(string(assistant, "role"))) continue;
            JsonObject user = source.get(i);
            if (!"user".equals(string(user, "role"))) continue;
            i--;
            JsonObject u = providerView(user, zone);
            JsonObject a = providerView(assistant, zone);
            JsonArray pair = new JsonArray();
            pair.add(u);
            pair.add(a);
            long pairTokens = Math.max(1, ReActContextBudget.estimateTokens(pair, null) - 256);
            long pairChars = (long) u.toString().length() + a.toString().length() + 2;
            if (tokens + pairTokens > availableTokens ||
                    chars + pairChars > Math.min(availableChars, ADAPTIVE_MAX_CHARS)) break;
            tokens += pairTokens;
            chars += pairChars;
            reversed.add(a);
            reversed.add(u);
        }
        return new ArrayList<>(reversed.reversed());
    }

    /** Retain the same complete-pair count in the persisted session, including private turn metadata. */
    static void trimAdaptiveHistory(List<JsonObject> history, ZoneId zone, long tokenBudget) {
        int keep = adaptiveProviderHistory(history, zone, tokenBudget, ADAPTIVE_MAX_CHARS).size();
        long chars = storedChars(history);
        while (history.size() >= 2 && (history.size() > keep || chars > ADAPTIVE_MAX_CHARS)) {
            chars -= storedChars(history.subList(0, 2));
            history.subList(0, 2).clear();
        }
    }

    static long storedChars(List<JsonObject> history) {
        long chars = 0;
        for (JsonObject message : history) chars += (long) message.toString().length() + 1;
        return chars;
    }

    static Instant lastActivity(List<JsonObject> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            JsonObject item = history.get(i);
            if (!"user".equals(string(item, "role"))) continue;
            var metadata = item.get(METADATA);
            return metadata != null && metadata.isJsonObject()
                    ? Objects.requireNonNullElse(instant(metadata.getAsJsonObject(), "accepted_at"), Instant.MIN) : Instant.MIN;
        }
        return Instant.MIN;
    }
    private static String relative(Instant previous, Instant now, ZoneId zone, String missing) {
        if (previous == null || previous.isAfter(now)) return previous == null ? missing : "время неизвестно (часы изменились)";
        ZonedDateTime local = previous.atZone(zone);
        long days = ChronoUnit.DAYS.between(local.toLocalDate(), now.atZone(zone).toLocalDate());
        long minutes = Duration.between(previous, now).toMinutes();
        String day = days == 0 ? "сегодня" : days == 1 ? "вчера" : days + " календ. дн. назад";
        String elapsed = minutes == 0 ? "<1 мин" : minutes < 60 ? minutes + " мин" : minutes / 60 + " ч " + minutes % 60 + " мин";
        return LOCAL_TIME.format(local) + " (" + day + "; прошло " + elapsed + ")";
    }

    private static String string(JsonObject json, String key) {
        var value = json.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }

    private static Instant instant(JsonObject json, String key) {
        try {
            Instant parsed = Instant.parse(string(json, key));
            return parsed.getEpochSecond() < -62135596800L || parsed.getEpochSecond() > 253402300799L ? null : parsed;
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }
}
