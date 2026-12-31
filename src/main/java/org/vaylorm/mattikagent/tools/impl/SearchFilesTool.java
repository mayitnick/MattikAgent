package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.agent.ReActContextBudget;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Инструмент поиска файлов по маске (glob / substring) в дереве директорий.
 */
public class SearchFilesTool implements AgentTool {

    private final SecurityManager securityManager;
    private final File serverRoot;
    private static final Gson GSON = new Gson();
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final int MAX_FILE_RESULTS_CHARS = 15_000;

    public SearchFilesTool(SecurityManager securityManager, File serverRoot) {
        this.securityManager = securityManager;
        this.serverRoot = serverRoot;
    }

    @Override
    public String getName() {
        return "search_files";
    }

    @Override
    public String getDescription() {
        return "Ищет файлы по имени или маске glob (например: '*.yml', '*sword*', '*.dsc') в указанной директории сервера.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Папка для поиска (по умолчанию 'plugins')");
        properties.add("path", pathProp);

        JsonObject patternProp = new JsonObject();
        patternProp.addProperty("type", "string");
        patternProp.addProperty("description", "Шаблон поиска (например, '*.yml', '*axe*', 'config*')");
        properties.add("pattern", patternProp);

        JsonObject limitProp = new JsonObject();
        limitProp.addProperty("type", "integer");
        limitProp.addProperty("description", "Максимальное количество результатов (по умолчанию 50)");
        properties.add("limit", limitProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("pattern");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String basePath = ToolArgsHelper.getPath(args);
        if (basePath == null || basePath.isBlank()) {
            basePath = "plugins";
        }
        if (".".equals(basePath.trim()) || securityManager.isServerRoot(securityManager.validateAndResolvePath(basePath))) {
            result.addProperty("success", false);
            result.addProperty("error", "Рекурсивный поиск из корня сервера запрещён. Укажите каталог из allowed_directories.");
            return result;
        }
        String pattern = args.has("pattern") ? args.get("pattern").getAsString().trim() : "*";
        int limit = args.has("limit") ? Math.max(1, Math.min(200, args.get("limit").getAsInt())) : 50;

        File root = securityManager.validateAndResolvePath(basePath);
        if (securityManager.isServerRoot(root)) {
            result.addProperty("success", false);
            result.addProperty("error", "Рекурсивный поиск из корня сервера запрещён. Укажите каталог из allowed_directories.");
            return result;
        }
        if (!root.exists() || !root.isDirectory()) {
            result.addProperty("success", false);
            result.addProperty("error", "Директория для поиска не найдена: " + basePath);
            return result;
        }

        if (pattern.length() > 1024) {
            result.addProperty("success", false);
            result.addProperty("error", "Шаблон поиска превышает 1024 символа.");
            return result;
        }
        String globPattern = pattern.contains("*") || pattern.contains("?") ? pattern : "*" + pattern + "*";
        PathMatcher matcher;
        try {
            matcher = FileSystems.getDefault().getPathMatcher("glob:" + globPattern);
        } catch (Exception e) {
            matcher = path -> path.getFileName().toString().toLowerCase(Locale.ROOT).contains(pattern.toLowerCase(Locale.ROOT));
        }

        JsonArray matches = new JsonArray();
        SearchBudget budget = new SearchBudget();
        if (GrepFilesTool.excludedRecursive(root, serverRoot)) {
            budget.partial = true;
            budget.skippedInternal++;
        } else searchRecursive(root, matcher, matches, limit, budget, 0);

        result.addProperty("success", true);
        result.addProperty("pattern", pattern);
        result.addProperty("base_path", basePath);
        result.addProperty("total_found", matches.size());
        if (budget.partial || matches.size() >= limit) {
            result.addProperty("truncated", true);
            result.addProperty("truncated_note", "Поиск ограничен временем, глубиной, объёмом и количеством результатов. Уточните каталог или шаблон.");
        }
        result.addProperty("scanned_entries", budget.entries);
        result.addProperty("skipped_internal", budget.skippedInternal);
        result.add("files", matches);
        result.addProperty("message", "Найдено " + matches.size() + " файлов по шаблону '" + pattern + "'.");
        return ReActContextBudget.boundToolResult(result, GrepFilesTool.MAX_RESULT_CHARS);
    }

    private void searchRecursive(File currentDir, PathMatcher matcher, JsonArray out, int limit, SearchBudget budget, int depth) {
        if (out.size() >= limit || !budget.canContinue()) return;
        if (depth > GrepFilesTool.MAX_DEPTH) { budget.partial = true; return; }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(currentDir.toPath())) {
            for (Path child : files) {
                if (out.size() >= limit || !budget.canContinue()) return;
                budget.entries++;
                File file = child.toFile();
                if (!securityManager.isPathAllowed(file)) continue;
                if (GrepFilesTool.excludedRecursive(file, serverRoot)) { budget.partial = true; budget.skippedInternal++; continue; }
                if (file.isDirectory()) {
                    searchRecursive(file, matcher, out, limit, budget, depth + 1);
                } else if (file.isFile() && matcher.matches(file.toPath().getFileName())) {
                    String relPath = serverRoot.toPath().toAbsolutePath().normalize().relativize(file.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/');
                    JsonObject item = new JsonObject();
                    item.addProperty("name", file.getName());
                    item.addProperty("path", relPath);
                    item.addProperty("size_bytes", file.length());
                    item.addProperty("last_modified", DATE_FORMAT.format(Instant.ofEpochMilli(file.lastModified())));
                    int cost = GSON.toJson(item).length() + 1;
                    if (budget.resultChars + cost > MAX_FILE_RESULTS_CHARS) {
                        budget.partial = true;
                        budget.resultFull = true;
                        return;
                    }
                    out.add(item);
                    budget.resultChars += cost;
                }
            }
        } catch (Exception e) { budget.partial = true; }
    }

    private static final class SearchBudget {
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GrepFilesTool.MAX_SCAN_SECONDS);
        private int entries;
        private int resultChars = 2;
        private int skippedInternal;
        private boolean partial;
        private boolean resultFull;
        private boolean canContinue() {
            if (resultFull) return false;
            if (entries >= GrepFilesTool.MAX_ENTRIES || System.nanoTime() - deadline >= 0) {
                partial = true;
                return false;
            }
            return true;
        }
    }
}