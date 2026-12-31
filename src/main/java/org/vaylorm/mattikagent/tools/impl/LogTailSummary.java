package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded diagnostic sampling; never edit a log or pretend to have scanned its full history. */
final class LogTailSummary {
    private static final int MAX_BYTES = 1_048_576;
    private static final int MAX_LINES = 2_000;
    private static final int MAX_GROUPS = 12;
    private static final Pattern TIME = Pattern.compile(
            "^\\[?(\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d{1,9})?)\\]?\\s*");
    private static final Pattern LOGGER = Pattern.compile(
            "^\\[([^\\]]+)/(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)]\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLUGIN = Pattern.compile("^\\[([^\\]]{1,80})]\\s*(.*)$");
    private static final Pattern EXCEPTION = Pattern.compile(
            "\\b((?:[a-zA-Z_$][a-zA-Z0-9_$]*\\.)*[a-zA-Z_$][a-zA-Z0-9_$]*(?:Exception|Error))\\b");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer\\s+[^\\s,;]+");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\b(api[_-]?key|access[_-]?token|refresh[_-]?token|password|passwd|secret|authorization|token)\\s*[:=]\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s,;]+)");

    private LogTailSummary() { }

    private record Key(String level, String source, String exception, String message) { }
    private static final class Group {
        private final Key key;
        private final String sample;
        private final String first;
        private String last;
        private int count = 1;
        Group(Key key, String sample, String time) {
            this.key = key; this.sample = sample; this.first = time; this.last = time;
        }
        void increment(String time) { count++; last = time; }
        JsonObject json() {
            JsonObject result = new JsonObject();
            result.addProperty("level", key.level());
            result.addProperty("source", clip(key.source(), 80));
            if (!key.exception().isEmpty()) result.addProperty("exception", clip(key.exception(), 160));
            result.addProperty("count", count);
            result.addProperty("sample", clip(sample, 300));
            if (!first.isEmpty()) result.addProperty("first_sample_time", first);
            if (!last.isEmpty()) result.addProperty("last_sample_time", last);
            return result;
        }
    }

    static JsonObject summarize(File file, String filename, int requestedLines, String query) throws IOException {
        JsonObject out = new JsonObject();
        if (filename.endsWith(".gz")) {
            out.addProperty("success", false);
            out.addProperty("error", "Summary uses a bounded plaintext tail. Use latest.log or read the selected archive with the ordinary log tool.");
            return out;
        }
        query = query == null ? "" : query.toLowerCase(Locale.ROOT);
        byte[] bytes;
        long total, start;
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            total = in.length();
            int size = (int)Math.min(MAX_BYTES, total);
            start = total - size;
            bytes = new byte[size];
            in.seek(start);
            in.readFully(bytes);
        }
        int offset = 0;
        // A byte-limited tail may begin inside a UTF-8 sequence or partial line.
        if (start != 0) {
            while (offset < bytes.length && bytes[offset] != '\n') offset++;
            if (offset < bytes.length) offset++;
        }
        String text = new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        String[] parts = text.split("\\r?\\n", -1);
        int end = parts.length;
        boolean finalPartial = bytes.length > offset && bytes[bytes.length - 1] != '\n';
        // Unlike a complete line, a partial last line cannot be reliable evidence.
        if (end > 0 && (parts[end - 1].isEmpty() || finalPartial)) end--;
        int count = Math.max(0, Math.min(Math.min(MAX_LINES, requestedLines), end));
        int begin = end - count;
        Map<Key, Group> grouped = new LinkedHashMap<>();
        int matches = 0;
        String firstTime = "", lastTime = "";
        String previousSource = "unknown";
        for (int i = begin; i < end; i++) {
            String raw = parts[i].strip();
            Matcher t = TIME.matcher(raw);
            String at = "";
            if (t.find()) {
                at = t.group(1).replace(',', '.');
                if (firstTime.isEmpty()) firstTime = at;
                lastTime = at;
                raw = raw.substring(t.end());
            }
            Matcher m = LOGGER.matcher(raw);
            String level = "", source = previousSource;
            if (m.matches()) {
                source = m.group(1); level = m.group(2).toUpperCase(Locale.ROOT); raw = m.group(3);
                Matcher plugin = PLUGIN.matcher(raw);
                if (plugin.matches()) { source = plugin.group(1); raw = plugin.group(2); }
                previousSource = source;
            }
            Matcher exception = EXCEPTION.matcher(raw);
            String exceptionClass = exception.find() ? exception.group(1) : "";
            boolean diagnostic = level.equals("WARN") || level.equals("ERROR") || level.equals("FATAL")
                    || !exceptionClass.isEmpty() || raw.startsWith("Caused by:");
            if (query.isBlank() ? !diagnostic : !parts[i].toLowerCase(Locale.ROOT).contains(query)) continue;
            matches++;
            String safe = redact(raw);
            source = clip(redact(source), 80);
            // Retain meaningful values, error class, plugin and message. Do not
            // split groups merely because timestamps or redacted credentials differ.
            Key key = new Key(level.isEmpty() ? "exception_or_text" : level, source, exceptionClass,
                    clip(safe, 1000));
            Group observed = grouped.get(key);
            if (observed == null) grouped.put(key, new Group(key, safe, at));
            else observed.increment(at);
        }
        JsonArray groups = new JsonArray();
        grouped.values().stream().sorted(Comparator.comparingInt((Group g) -> g.count).reversed())
                .limit(MAX_GROUPS).map(Group::json).forEach(groups::add);
        out.addProperty("success", true);
        out.addProperty("log_file", filename);
        out.addProperty("summary", true);
        out.addProperty("scope", "Bounded recent complete-line tail only; not a full-history search.");
        out.addProperty("sampled_tail_bytes", bytes.length);
        out.addProperty("sampled_lines", count);
        out.addProperty("matched_lines", matches);
        out.addProperty("unique_groups", grouped.size());
        out.addProperty("groups_truncated", grouped.size() > MAX_GROUPS);
        out.addProperty("partial_tail", start > 0 || begin > 0 || finalPartial);
        if (!firstTime.isEmpty()) out.addProperty("first_sample_time", firstTime);
        if (!lastTime.isEmpty()) out.addProperty("last_sample_time", lastTime);
        out.add("groups", groups);
        return out;
    }

    private static String redact(String s) {
        return SECRET.matcher(BEARER.matcher(s).replaceAll("Bearer [redacted]")).replaceAll("$1=[redacted]");
    }
    private static String clip(String s, int max) {
        if (s.length() <= max) return s;
        int end = max - 3;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "...";
    }
}
