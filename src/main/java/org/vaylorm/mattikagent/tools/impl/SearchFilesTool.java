package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Инструмент поиска файлов по маске (glob / substring) в дереве директорий.
 */
public class SearchFilesTool implements AgentTool {

    private final SecurityManager securityManager;
    private final File serverRoot;
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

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

        String globPattern = pattern.contains("*") || pattern.contains("?") ? pattern : "*" + pattern + "*";
        PathMatcher matcher;
        try {
            matcher = FileSystems.getDefault().getPathMatcher("glob:" + globPattern);
        } catch (Exception e) {
            matcher = path -> path.getFileName().toString().toLowerCase().contains(pattern.toLowerCase());
        }

        JsonArray matches = new JsonArray();
        searchRecursive(root, matcher, matches, limit);

        result.addProperty("success", true);
        result.addProperty("pattern", pattern);
        result.addProperty("base_path", basePath);
        result.addProperty("total_found", matches.size());
        result.add("files", matches);
        result.addProperty("message", "Найдено " + matches.size() + " файлов по шаблону '" + pattern + "'.");
        return result;
    }

    private void searchRecursive(File currentDir, PathMatcher matcher, JsonArray out, int limit) {
        if (out.size() >= limit) return;
        File[] files = currentDir.listFiles();
        if (files == null) return;

        for (File f : files) {
            if (out.size() >= limit) return;
            if (!securityManager.isPathAllowed(f)) continue;
            if (f.isDirectory()) {
                searchRecursive(f, matcher, out, limit);
            } else {
                if (matcher.matches(f.toPath().getFileName())) {
                    String relPath = serverRoot.toPath().relativize(f.toPath()).toString().replace('\\', '/');
                    JsonObject item = new JsonObject();
                    item.addProperty("name", f.getName());
                    item.addProperty("path", relPath);
                    item.addProperty("size_bytes", f.length());
                    item.addProperty("last_modified", dateFormat.format(new Date(f.lastModified())));
                    out.add(item);
                }
            }
        }
    }
}
