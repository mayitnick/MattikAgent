package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonObject;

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
    private static final String METADATA = "_mattik_turn_v1";
    private static final int MAX_HISTORY_CHARS = 32_000;
    private static final int MAX_HISTORY_MESSAGES = 48;
    private static final int MAX_STORED_PART = 8_000;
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
