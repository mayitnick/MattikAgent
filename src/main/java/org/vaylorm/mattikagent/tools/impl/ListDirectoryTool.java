package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;

/**
 * Инструмент для просмотра содержимого директорий сервера.
 */
public class ListDirectoryTool implements AgentTool {

    private final SecurityManager securityManager;
    private final File serverRoot;
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

    public ListDirectoryTool(SecurityManager securityManager, File serverRoot) {
        this.securityManager = securityManager;
        this.serverRoot = serverRoot;
    }

    @Override
    public String getName() {
        return "list_directory";
    }

    @Override
    public String getDescription() {
        return "Показывает список файлов и подпапок в указанной директории сервера (например: 'plugins', 'plugins/ExecutableItems/items', 'config').";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к директории (например: 'plugins' или 'plugins/ExecutableItems/items')");
        properties.add("path", pathProp);

        JsonObject depthProp = new JsonObject();
        depthProp.addProperty("type", "integer");
        depthProp.addProperty("description", "Глубина сканирования (1 для текущей папки, 2 для включения подпапок). По умолчанию 1.");
        properties.add("depth", depthProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String path = ToolArgsHelper.getPath(args);
        if (path == null || path.isBlank()) {
            path = ".";
        }
        int depth = args.has("depth") ? Math.max(1, Math.min(3, args.get("depth").getAsInt())) : 1;

        File targetDir = securityManager.validateAndResolvePath(path);
        if (securityManager.isServerRoot(targetDir)) {
            result.addProperty("success", false);
            result.addProperty("error", "Просмотр листинга корня сервера запрещён. Укажите каталог из allowed_directories (например, 'plugins').");
            return result;
        }
        if (!targetDir.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Директория не найдена: " + path);
            return result;
        }

        if (!targetDir.isDirectory()) {
            result.addProperty("success", false);
            result.addProperty("error", "Указанный путь является файлом, а не директорией: " + path + ". Используйте read_config.");
            return result;
        }

        JsonArray entriesArr = new JsonArray();
        int[] counts = new int[]{0, 0}; // [files, dirs]
        int maxEntries = 60;
        listRecursive(targetDir, targetDir, 1, depth, entriesArr, counts, maxEntries);

        result.addProperty("success", true);
        result.addProperty("path", path);
        result.addProperty("total_files", counts[0]);
        result.addProperty("total_directories", counts[1]);
        result.add("entries", entriesArr);

        int totalFound = counts[0] + counts[1];
        if (totalFound > maxEntries) {
            result.addProperty("truncated", true);
            result.addProperty("message", "Показано " + entriesArr.size() + " элементов из " + totalFound + " (всего: " + counts[1] + " папок, " + counts[0] + " файлов). Для точечного поиска используйте search_files или grep_files.");
        } else {
            result.addProperty("message", "Найдено " + counts[1] + " папок и " + counts[0] + " файлов в '" + path + "'.");
        }
        return result;
    }

    private void listRecursive(File baseDir, File currentDir, int currentDepth, int maxDepth, JsonArray out, int[] counts, int maxEntries) {
        File[] files = currentDir.listFiles();
        if (files == null) return;

        Arrays.sort(files, Comparator.comparing((File f) -> !f.isDirectory()).thenComparing(File::getName));

        for (File f : files) {
            if (!securityManager.isPathAllowed(f)) continue;
            String relPath = serverRoot.toPath().relativize(f.toPath()).toString().replace('\\', '/');
            boolean isDir = f.isDirectory();

            if (isDir) {
                counts[1]++;
            } else {
                counts[0]++;
            }

            if (out.size() < maxEntries) {
                JsonObject item = new JsonObject();
                item.addProperty("name", f.getName());
                item.addProperty("path", relPath);
                item.addProperty("is_dir", isDir);
                if (!isDir) {
                    item.addProperty("size", formatSize(f.length()));
                }
                out.add(item);
            }

            if (isDir && currentDepth < maxDepth) {
                listRecursive(baseDir, f, currentDepth + 1, maxDepth, out, counts, maxEntries);
            }
        }
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
