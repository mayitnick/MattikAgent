package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.zip.GZIPInputStream;

public class GetServerLogsTool implements AgentTool {

    private static final long MAX_SCAN_CHARS = 8L * 1024 * 1024;
    private static final int MAX_LINE_CHARS = 4096, MAX_RESULT_CHARS = 16 * 1024, MAX_CONTEXT = 8;
    private final File serverRoot;
    private final AgentConfig config;

    public GetServerLogsTool(File serverRoot, AgentConfig config) {
        if (serverRoot == null) {
            serverRoot = new File(".").getAbsoluteFile();
        }
        this.serverRoot = serverRoot;
        this.config = config;
    }

    @Override
    public String getName() {
        return "get_server_logs";
    }

    @Override
    public String getDescription() {
        return "Читает строки серверного журнала (logs/latest.log или архивные *.log.gz) для диагностики ошибок, варнингов и анализа действий игроков. " +
                "Поддерживает чтение запакованных логов .gz, фильтрацию по ключевым словам (query) и просмотр списка доступных файлов журналов (list_files). При поиске сохраняется ограниченный контекст вокруг совпадений; соседние строки не доказывают причину ошибки.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject linesProp = new JsonObject();
        linesProp.addProperty("type", "integer");
        linesProp.addProperty("description", "Количество последних строк журнала для чтения (по умолчанию 50, максимум " + config.getMaxLogLines() + ")");
        properties.add("lines", linesProp);

        JsonObject fileProp = new JsonObject();
        fileProp.addProperty("type", "string");
        fileProp.addProperty("description", "Имя файла лога в папке logs/ (например: 'latest.log' или '2026-10-22-4.log.gz'). По умолчанию: 'latest.log'.");
        properties.add("log_file", fileProp);

        JsonObject queryProp = new JsonObject();
        queryProp.addProperty("type", "string");
        queryProp.addProperty("description", "Необязательный поисковый запрос (фильтр) для поиска конкретных ошибок, ников игроков или команд в логах.");
        properties.add("query", queryProp);
        JsonObject context = new JsonObject();
        context.addProperty("type", "integer");
        context.addProperty("description", "Adjacent lines before and after each query match (default 3, 0 to 8). Useful for multi-line diagnostics. Total output remains bounded by lines and size.");
        properties.add("context_lines", context);

        JsonObject listProp = new JsonObject();
        listProp.addProperty("type", "boolean");
        listProp.addProperty("description", "Если true, возвращает список доступных файлов логов в папке logs/ с их размерами и датами.");
        properties.add("list_files", listProp);

        JsonObject summary = new JsonObject();
        summary.addProperty("type", "boolean");
        summary.addProperty("description", "For broad console-spam requests: summarize repeated WARN/ERROR/exception lines in a bounded recent plaintext log tail. Returns counts, source, exception and representative samples; not a full log scan. Optional query filters the sampled lines.");
        properties.add("summary", summary);

        schema.add("properties", properties);
        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        File logsDir = new File(serverRoot, "logs");

        // Режим вывода списка файлов логов
        if (args.has("list_files") && args.get("list_files").getAsBoolean()) {
            if (!logsDir.exists() || !logsDir.isDirectory()) {
                result.addProperty("success", false);
                result.addProperty("error", "Папка logs/ не найдена.");
                return result;
            }

            File[] files = logsDir.listFiles();
            if (files == null) files = new File[0];
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());

            JsonArray fileList = new JsonArray();
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            int count = 0;
            for (File f : files) {
                if (f.isFile() && (f.getName().endsWith(".log") || f.getName().endsWith(".log.gz"))) {
                    JsonObject fi = new JsonObject();
                    fi.addProperty("name", f.getName());
                    fi.addProperty("size_kb", f.length() / 1024);
                    fi.addProperty("modified", sdf.format(new Date(f.lastModified())));
                    fileList.add(fi);
                    count++;
                    if (count >= 20) break;
                }
            }

            result.addProperty("success", true);
            result.addProperty("total_files", count);
            result.add("files", fileList);
            return result;
        }

        int requestedLines = 50;
        if (args.has("lines") && !args.get("lines").isJsonNull()) {
            requestedLines = Math.min(config.getMaxLogLines(), Math.max(1, args.get("lines").getAsInt()));
        }

        String logFileName = "latest.log";
        if (args.has("log_file") && !args.get("log_file").isJsonNull() && !args.get("log_file").getAsString().isBlank()) {
            logFileName = args.get("log_file").getAsString().trim();
            // Предотвращение path traversal внутри папки логов
            if (logFileName.contains("/") || logFileName.contains("\\") || logFileName.contains("..")) {
                result.addProperty("success", false);
                result.addProperty("error", "Указывайте только имя файла внутри папки logs/ (без путей).");
                return result;
            }
        }

        File logFile = new File(logsDir, logFileName);
        // Do not let a linked log escape the server's own logs directory.
        if (Files.isSymbolicLink(logsDir.toPath()) || Files.isSymbolicLink(logFile.toPath())
                || !Files.isRegularFile(logFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            result.addProperty("success", false);
            result.addProperty("error", "Файл логов logs/" + logFileName + " не найден.");
            return result;
        }

        if (!logFile.toPath().toRealPath().startsWith(logsDir.toPath().toRealPath())
                || !logsDir.toPath().toRealPath().startsWith(serverRoot.toPath().toRealPath())) {
            result.addProperty("success", false);
            result.addProperty("error", "Log path leaves server logs directory.");
            return result;
        }
        String query = args.has("query") && !args.get("query").isJsonNull() ? args.get("query").getAsString().trim().toLowerCase(Locale.ROOT) : "";

        if (args.has("summary") && args.get("summary").getAsBoolean()) {
            int summaryLines = args.has("lines") && !args.get("lines").isJsonNull()
                    ? Math.max(1, Math.min(2000, args.get("lines").getAsInt())) : 1000;
            return LogTailSummary.summarize(logFile, logFileName, summaryLines, query);
        }

        int context = query.isBlank() ? 0 : args.has("context_lines") && !args.get("context_lines").isJsonNull()
                ? Math.max(0, Math.min(MAX_CONTEXT, args.get("context_lines").getAsInt())) : 3;
        LogSelection selected = select(logFile, logFileName.endsWith(".gz"), Math.min(2000, requestedLines), query, context);
        JsonArray array = new JsonArray();
        for (IndexedLine line : selected.lines) array.add(line.text);
        result.addProperty("success", true);
        result.addProperty("log_file", logFileName);
        result.addProperty("lines_count", selected.lines.size());
        result.addProperty("scan_limited", selected.scanLimited);
        result.addProperty("truncated", selected.truncated);
        if (!query.isBlank()) {
            result.addProperty("filtered_by", query);
            result.addProperty("context_lines", context);
            result.addProperty("matched_lines_in_scan", selected.matches);
            result.addProperty("context_note", "Adjacent lines are diagnostic context; not every returned line matches the query or belongs to the same event.");
        }
        if (selected.scanLimited) result.addProperty("scan_note", "Bounded scan; omitted portions were not searched. For large gzip archives only the scanned prefix is represented.");
        if (selected.truncated) result.addProperty("truncated_note", "Older selected lines or oversized lines omitted to retain the newest bounded diagnostic context.");
        result.add("logs", array);
        return result;
    }

    private record IndexedLine(long index, String text) {}
    private record LogSelection(List<IndexedLine> lines, boolean scanLimited, boolean truncated, long matches) {}
    private record PhysicalLine(String text, int consumed, boolean clipped) {}

    /** Read no more than the remaining scan budget, without storing giant physical lines. */
    private static PhysicalLine physicalLine(Reader r, int remaining) throws java.io.IOException {
        StringBuilder text = new StringBuilder();
        int consumed = 0;
        boolean clipped = false;
        while (consumed < remaining) {
            int c = r.read();
            if (c < 0) break;
            consumed++;
            if (c == '\n') break;
            if (c == '\r') continue;
            if (text.length() < MAX_LINE_CHARS) text.append((char)c);
            else clipped = true;
        }
        if (consumed == 0) return null;
        if (consumed >= remaining) clipped = true;
        return new PhysicalLine(text.toString(), consumed, clipped);
    }

    private static LogSelection select(File file, boolean gzip, int maxLines, String query, int context) throws Exception {
        Deque<IndexedLine> previous = new ArrayDeque<>(), selected = new ArrayDeque<>();
        long scanned = 0, index = 0, matches = 0, lastSelected = -1;
        int after = 0, chars = 0;
        boolean scanLimited = false, truncated = false;
        try (FileInputStream raw = new FileInputStream(file)) {
            if (!gzip && raw.getChannel().size() > MAX_SCAN_CHARS) {
                raw.getChannel().position(raw.getChannel().size() - MAX_SCAN_CHARS);
                scanLimited = true;
            }
            try (InputStream input = gzip ? new GZIPInputStream(raw) : raw;
                 BufferedReader r = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                if (scanLimited && !gzip) {
                    // Starting inside a physical line must not fabricate a match.
                    PhysicalLine discarded = physicalLine(r, (int)MAX_SCAN_CHARS);
                    if (discarded != null) scanned += discarded.consumed;
                }
                PhysicalLine line;
                while (scanned < MAX_SCAN_CHARS
                        && (line = physicalLine(r, (int)(MAX_SCAN_CHARS - scanned))) != null) {
                    scanned += line.consumed;
                    if (line.clipped) truncated = true;
                    // Search raw, redact before retention. Matching/context lines use the same path.
                    boolean match = query.isBlank() || line.text.toLowerCase(Locale.ROOT).contains(query);
                    String text = ExecuteCommandTool.redactOutput(line.text);
                    if (line.clipped) text += " [line truncated]";
                    IndexedLine current = new IndexedLine(index++, text);
                    if (match) {
                        matches++;
                        for (IndexedLine prev : previous) if (prev.index > lastSelected) {
                            selected.addLast(prev); chars += prev.text.length() + 1; lastSelected = prev.index;
                        }
                        after = context + 1;
                    }
                    if (after > 0) {
                        if (current.index > lastSelected) {
                            selected.addLast(current); chars += current.text.length() + 1; lastSelected = current.index;
                        }
                        after--;
                    }
                    while (selected.size() > maxLines || chars > MAX_RESULT_CHARS) {
                        IndexedLine removed = selected.removeFirst();
                        chars -= removed.text.length() + 1; truncated = true;
                    }
                    if (context > 0) {
                        previous.addLast(current);
                        if (previous.size() > context) previous.removeFirst();
                    }
                }
                if (scanned >= MAX_SCAN_CHARS) scanLimited = true;
            }
        }
        return new LogSelection(new ArrayList<>(selected), scanLimited, truncated, matches);
    }

}
