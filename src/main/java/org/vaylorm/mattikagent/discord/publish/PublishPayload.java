package org.vaylorm.mattikagent.discord.publish;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Set;
import java.util.regex.Pattern;

/** Only the fields of the supported Discord Create Message subset may cross the boundary. */
final class PublishPayload {
    static final Pattern ID = Pattern.compile("[1-9][0-9]{16,19}");
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private PublishPayload() {}

    static String normalize(String source, String destination, String reply) {
        if (source == null || source.length() > 19_000 || !id(destination) || (reply != null && !id(reply))) {
            throw new IllegalArgumentException("Invalid length or destination");
        }
        JsonObject input = object(JsonParser.parseString(source), "content", "embeds", "poll");
        JsonObject result = new JsonObject();
        putText(input, result, "content", 2000, false);
        if (input.has("embeds")) {
            JsonArray embeds = array(input.get("embeds"), 1, 3);
            JsonArray safe = new JsonArray();
            int total = 0;
            for (JsonElement entry : embeds) {
                JsonObject item = object(entry, "title", "description", "color", "fields", "footer");
                JsonObject embed = new JsonObject();
                total += putText(item, embed, "title", 256, false);
                total += putText(item, embed, "description", 4096, false);
                if (item.has("fields")) {
                    JsonArray safeFields = new JsonArray();
                    for (JsonElement field : array(item.get("fields"), 1, 25)) {
                        JsonObject f = object(field, "name", "value", "inline");
                        JsonObject safeField = new JsonObject();
                        total += putText(f, safeField, "name", 256, true);
                        total += putText(f, safeField, "value", 1024, true);
                        if (f.has("inline")) safeField.addProperty("inline", bool(f.get("inline")));
                        safeFields.add(safeField);
                    }
                    embed.add("fields", safeFields);
                }
                if (item.has("footer")) {
                    JsonObject footer = object(item.get("footer"), "text");
                    JsonObject safeFooter = new JsonObject();
                    total += putText(footer, safeFooter, "text", 2048, true);
                    embed.add("footer", safeFooter);
                }
                if (embed.size() == 0) throw new IllegalArgumentException("Embed needs visible content");
                if (item.has("color")) embed.addProperty("color", integer(item.get("color"), 0, 0xFFFFFF));
                safe.add(embed);
            }
            if (total > 6000) throw new IllegalArgumentException("Too much embed text");
            result.add("embeds", safe);
        }
        if (input.has("poll")) {
            if (input.has("embeds")) throw new IllegalArgumentException("Use an embed or a poll, not both");
            JsonObject poll = object(input.get("poll"), "question", "answers", "duration", "allow_multiselect");
            JsonObject safe = new JsonObject();
            safe.add("question", media(poll.get("question"), 300));
            JsonArray answers = new JsonArray();
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (JsonElement answer : array(poll.get("answers"), 2, 10)) {
                JsonObject wrapper = object(answer, "poll_media");
                JsonObject safeMedia = media(wrapper.get("poll_media"), 55);
                if (!seen.add(safeMedia.get("text").getAsString().strip().toLowerCase(java.util.Locale.ROOT))) {
                    throw new IllegalArgumentException("Duplicate poll answer");
                }
                JsonObject safeAnswer = new JsonObject();
                safeAnswer.add("poll_media", safeMedia);
                answers.add(safeAnswer);
            }
            safe.add("answers", answers);
            safe.addProperty("duration", poll.has("duration") ? integer(poll.get("duration"), 1, 168) : 24);
            safe.addProperty("allow_multiselect", poll.has("allow_multiselect") && bool(poll.get("allow_multiselect")));
            safe.addProperty("layout_type", 1);
            result.add("poll", safe);
        }
        if (result.size() == 0) throw new IllegalArgumentException("Empty message");
        if (reply != null) {
            JsonObject reference = new JsonObject();
            reference.addProperty("message_id", reply);
            reference.addProperty("channel_id", destination);
            reference.addProperty("fail_if_not_exists", true);
            result.add("message_reference", reference);
        }
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray());
        mentions.addProperty("replied_user", false);
        result.add("allowed_mentions", mentions);
        return JSON.toJson(result);
    }

    static boolean id(String value) { return value != null && ID.matcher(value).matches(); }

    private static JsonObject media(JsonElement source, int max) {
        JsonObject output = new JsonObject();
        putText(object(source, "text"), output, "text", max, true);
        return output;
    }

    private static JsonObject object(JsonElement source, String... allowed) {
        if (source == null || !source.isJsonObject()) throw new IllegalArgumentException("Expected object");
        JsonObject obj = source.getAsJsonObject();
        if (!Set.of(allowed).containsAll(obj.keySet())) throw new IllegalArgumentException("Unexpected field");
        return obj;
    }

    private static JsonArray array(JsonElement source, int min, int max) {
        if (source == null || !source.isJsonArray()) throw new IllegalArgumentException("Expected array");
        JsonArray array = source.getAsJsonArray();
        if (array.size() < min || array.size() > max) throw new IllegalArgumentException("Array size out of bounds");
        return array;
    }

    private static int putText(JsonObject input, JsonObject out, String key, int max, boolean required) {
        if (!input.has(key) && !required) return 0;
        JsonElement element = input.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected text");
        }
        String value = element.getAsString();
        if (value.isBlank() || value.length() > max || value.matches("(?s).*[\\p{Cc}&&[^\\r\\n\\t]].*")) {
            throw new IllegalArgumentException("Invalid text");
        }
        out.addProperty(key, value);
        return value.length();
    }

    private static int integer(JsonElement element, int min, int max) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer");
        }
        int value = element.getAsBigDecimal().intValueExact();
        if (value < min || value > max) throw new IllegalArgumentException("Integer out of bounds");
        return value;
    }

    private static boolean bool(JsonElement element) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Expected boolean");
        }
        return element.getAsBoolean();
    }
}
