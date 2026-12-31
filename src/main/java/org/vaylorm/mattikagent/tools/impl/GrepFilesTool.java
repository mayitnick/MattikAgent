package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.agent.ReActContextBudget;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Инструмент полнотекстового поиска содержимого внутри файлов с номерами строк и контекстом (как grep в OpenCode).
 */
public class GrepFilesTool implements AgentTool {

    static final int MAX_RESULT_CHARS = 24_000;
    private static final Gson GSON = new Gson();
    private static final int MAX_LINE_CHARS = 4096;
    private static final int MAX_PREVIEW_CHARS = 1024;
    private static final int MAX_MATCHES_JSON_CHARS = 10_000;
    private static final int MAX_FORMAT_JSON_CHARS = 8_000;
    private static final long MAX_FILE_BYTES = 3L * 1024 * 1024;
    private static final long MAX_SCAN_CHARS = 8L * 1024 * 1024;
    private static final long MAX_REGEX_STEPS = 16L * 1024 * 1024;
    static final int MAX_ENTRIES = 10_000;
    static final int MAX_DEPTH = 32;
    static final int MAX_SCAN_SECONDS = 3;

    private final SecurityManager securityManager;
    private final File serverRoot;

    public GrepFilesTool(SecurityManager securityManager, File serverRoot) {
        this.securityManager = securityManager;
        this.serverRoot = serverRoot;
    }

    @Override
    public String getName() {
        return "grep_files";
    }

    @Override
    public String getDescription() {
        return "Ищет фрагмент текста или регулярное выражение внутри файлов (YAML, DSC, SK, properties, JSON) с выводом точных номеров строк и контекста (как в OpenCode grep).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Папка или конкретный файл для поиска (например, 'plugins/ExecutableItems' или 'plugins/Denizen/scripts')");
        properties.add("path", pathProp);

        JsonObject queryProp = new JsonObject();
        queryProp.addProperty("type", "string");
        queryProp.addProperty("description", "Текст или регулярное выражение для поиска");
        properties.add("query", queryProp);

        JsonObject caseProp = new JsonObject();
        caseProp.addProperty("type", "boolean");
        caseProp.addProperty("description", "Учитывать регистр (по умолчанию false)");
        properties.add("case_sensitive", caseProp);

        JsonObject contextProp = new JsonObject();
        contextProp.addProperty("type", "integer");
        contextProp.addProperty("description", "Количество строк контекста до и после совпадения (по умолчанию 1)");
        properties.add("context_lines", contextProp);

        JsonObject limitProp = new JsonObject();
        limitProp.addProperty("type", "integer");
        limitProp.addProperty("description", "Максимальное число найденных совпадений (по умолчанию 30)");
        properties.add("max_matches", limitProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        required.add("query");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String path = args.get("path").getAsString().trim();
        String query = args.get("query").getAsString();
        boolean caseSensitive = args.has("case_sensitive") && args.get("case_sensitive").getAsBoolean();
        int contextLines = args.has("context_lines") ? Math.max(0, Math.min(5, args.get("context_lines").getAsInt())) : 1;
        int maxMatches = args.has("max_matches") ? Math.max(1, Math.min(100, args.get("max_matches").getAsInt())) : 30;

        File target = securityManager.validateAndResolvePath(path);
        if (securityManager.isServerRoot(target)) {
            result.addProperty("success", false);
            result.addProperty("error", "Рекурсивный поиск из корня сервера запрещён. Укажите каталог из allowed_directories.");
            return result;
        }
        if (!target.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Путь не найден: " + path);
            return result;
        }

        if (query.length() > 1024) {
            result.addProperty("success", false);
            result.addProperty("error", "Поисковый запрос превышает 1024 символа.");
            return result;
        }

        Pattern pattern;
        try {
            int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            pattern = Pattern.compile(query, flags);
        } catch (Exception e) {
            pattern = Pattern.compile(Pattern.quote(query), caseSensitive ? 0 : Pattern.CASE_INSENSITIVE);
        }

        JsonArray matchesArr = new JsonArray();
        StringBuilder formatted = new StringBuilder();
        int[] totalFound = new int[]{0};

        ScanBudget budget = new ScanBudget();
        if (target.isDirectory() && excludedRecursive(target, serverRoot)) {
            budget.partial = true;
            budget.skippedInternal++;
        } else {
            grepRecursive(target, pattern, contextLines, maxMatches, matchesArr, formatted, totalFound, budget, 0, true);
        }

        result.addProperty("success", true);
        result.addProperty("query", query);
        result.addProperty("total_matches", totalFound[0]);
        if (budget.partial || totalFound[0] >= maxMatches) {
            result.addProperty("truncated", true);
            result.addProperty("truncated_note", "Поиск имеет лимиты времени, объёма, строк и результатов. Уточните путь или запрос для продолжения.");
        }
        result.addProperty("scanned_files", budget.files);
        result.addProperty("skipped_internal", budget.skippedInternal);
        result.addProperty("skipped_long_lines", budget.skippedLongLines);
        result.add("matches", matchesArr);
        result.addProperty("formatted_output", formatted.toString().stripTrailing());
        result.addProperty("message", "Найдено " + totalFound[0] + " совпадений для '" + query + "'.");
        return ReActContextBudget.boundToolResult(result, MAX_RESULT_CHARS);
    }

    /** Internal data excluded from broad discovery; managed session/context data is always denied. */
    static boolean excludedRecursive(File file, File serverRoot) {
        Path relative;
        try {
            relative = serverRoot.toPath().toAbsolutePath().normalize().relativize(file.toPath().toAbsolutePath().normalize());
        } catch (IllegalArgumentException ex) { return true; }
        boolean ownData = relative.getNameCount() >= 2 && "plugins".equalsIgnoreCase(relative.getName(0).toString())
                && "MattikAgent".equalsIgnoreCase(relative.getName(1).toString());
        for (Path part : relative) {
            String name = part.toString().toLowerCase(Locale.ROOT);
            if (name.equals("backups") || name.startsWith("agent-debug")) return true;
            if (ownData && (name.equals("sessions.json") || name.equals("logs-archive") || name.equals("project-context") || name.startsWith(".sessions-"))) return true;
        }
        return false;
    }

    private void grepRecursive(File file, Pattern pattern, int contextLines, int limit, JsonArray outArr,
                               StringBuilder formattedOut, int[] totalFound, ScanBudget budget, int depth, boolean explicit) {
        if (totalFound[0] >= limit || !budget.canContinue()) return;
        if (++budget.entries > MAX_ENTRIES || depth > MAX_DEPTH) { budget.partial = true; return; }
        if (!explicit && excludedRecursive(file, serverRoot)) { budget.skippedInternal++; budget.partial = true; return; }
        if (!securityManager.isPathAllowed(file)) return;
        if (file.isDirectory()) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(file.toPath())) {
                for (Path child : children) {
                    if (totalFound[0] >= limit || !budget.canContinue()) break;
                    grepRecursive(child.toFile(), pattern, contextLines, limit, outArr, formattedOut, totalFound, budget, depth + 1, false);
                }
            } catch (Exception e) { budget.partial = true; }
            return;
        }
        if (!file.isFile()) return;
        if (!explicit && file.length() > MAX_FILE_BYTES) { budget.partial = true; return; }
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".gz") || name.endsWith(".dat") || name.endsWith(".png")) return;
        budget.files++;
        String relPath = serverRoot.toPath().toAbsolutePath().normalize().relativize(file.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/');
        boolean fileHeaderPrinted = false;
        Deque<String[]> beforeLines = new ArrayDeque<>(contextLines);
        int afterRemaining = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            int lineNum = 0;
            while (totalFound[0] < limit && budget.canContinue() && (line = readBoundedLine(reader, budget)) != null) {
                lineNum++;
                boolean matched = pattern.matcher(new BudgetedSequence(line, budget)).find();
                if (!matched && afterRemaining == 0 && contextLines == 0) continue;
                String preview = preview(line);
                if (matched) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("file", relPath);
                    entry.addProperty("line", lineNum);
                    entry.addProperty("content", preview.trim());
                    int cost = GSON.toJson(entry).length() + 1;
                    if (budget.matchChars + cost > MAX_MATCHES_JSON_CHARS) { budget.partial = true; budget.resultFull = true; break; }
                    outArr.add(entry);
                    budget.matchChars += cost;
                    totalFound[0]++;
                    if (!fileHeaderPrinted) {
                        appendFormatted(formattedOut, budget, "\n📁 " + relPath + ":\n");
                        fileHeaderPrinted = true;
                    }
                    for (String[] ctx : beforeLines) appendFormatted(formattedOut, budget, "  " + ctx[0] + ": " + ctx[1] + "\n");
                    appendFormatted(formattedOut, budget, "> " + lineNum + ": " + preview + "\n");
                    beforeLines.clear();
                    afterRemaining = contextLines;
                } else if (afterRemaining > 0) {
                    appendFormatted(formattedOut, budget, "  " + lineNum + ": " + preview + "\n");
                    afterRemaining--;
                } else if (contextLines > 0) {
                    beforeLines.addLast(new String[]{String.valueOf(lineNum), preview});
                    if (beforeLines.size() > contextLines) beforeLines.pollFirst();
                }
            }
        } catch (ScanLimit | StackOverflowError e) { budget.partial = true; budget.resultFull = true; }
        catch (Exception e) { budget.partial = true; }
    }

    /** Read a physical line without allocating arbitrary-length log/JSONL strings. */
    private static String readBoundedLine(BufferedReader reader, ScanBudget budget) throws java.io.IOException {
        StringBuilder line = new StringBuilder();
        boolean sawAny = false;
        boolean clipped = false;
        int ch;
        while ((ch = reader.read()) != -1) {
            sawAny = true;
            if (++budget.scanChars > MAX_SCAN_CHARS || ((budget.scanChars & 4095) == 0 && !budget.canContinue())) {
                throw new ScanLimit();
            }
            if (ch == '\n') break;
            if (line.length() < MAX_LINE_CHARS) line.append((char) ch);
            else clipped = true;
        }
        if (!sawAny) return null;
        if (clipped) { budget.partial = true; budget.skippedLongLines++; }
        if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') line.setLength(line.length() - 1);
        return line.toString();
    }

    private static String preview(String line) {
        String masked = ReadConfigTool.maskSensitiveLine(line);
        if (masked.length() > MAX_PREVIEW_CHARS) return masked.substring(0, MAX_PREVIEW_CHARS) + "... [truncated]";
        return masked;
    }

    private static void appendFormatted(StringBuilder out, ScanBudget budget, String text) {
        int cost = GSON.toJson(text).length() - 2;
        if (budget.formatChars + cost <= MAX_FORMAT_JSON_CHARS) {
            out.append(text);
            budget.formatChars += cost;
        } else budget.partial = true;
    }

    private static final class ScanBudget {
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MAX_SCAN_SECONDS);
        private long scanChars;
        private long regexSteps;
        private int entries;
        private int files;
        private int matchChars = 2;
        private int formatChars;
        private int skippedInternal;
        private int skippedLongLines;
        private boolean partial;
        private boolean resultFull;
        private boolean canContinue() {
            if (resultFull) return false;
            if (entries >= MAX_ENTRIES || scanChars >= MAX_SCAN_CHARS || System.nanoTime() - deadline >= 0) {
                partial = true;
                return false;
            }
            return true;
        }
    }
    private static final class ScanLimit extends RuntimeException { }

    /** Java regex can backtrack; limit actual character accesses as well as input length. */
    private record BudgetedSequence(String value, ScanBudget budget) implements CharSequence {
        @Override public int length() { return value.length(); }
        @Override public char charAt(int index) {
            if (++budget.regexSteps > MAX_REGEX_STEPS || ((budget.regexSteps & 1023) == 0 && !budget.canContinue())) throw new ScanLimit();
            return value.charAt(index);
        }
        @Override public CharSequence subSequence(int start, int end) { return new BudgetedSequence(value.substring(start, end), budget); }
        @Override public String toString() { return value; }
    }
}