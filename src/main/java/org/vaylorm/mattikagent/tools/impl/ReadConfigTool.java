package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Инструмент чтения файлов с поддержкой номеров строк и постраничного чтения (offset / limit)
 * по аналогии с OpenCode read.
 */
public class ReadConfigTool implements AgentTool {

    private final SecurityManager securityManager;

    public ReadConfigTool(SecurityManager securityManager) {
        this.securityManager = securityManager;
    }

    @Override
    public String getName() {
        return "read_config";
    }

    @Override
    public String getDescription() {
        return "Безопасно читает файл конфигурации или скрипта с номерами строк. Поддерживает чтение отрывками через offset и limit (как в OpenCode), чтобы экономно исследовать большие файлы. Каждая строка предваряется номером 'N: '.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к файлу (например: 'plugins/ExecutableItems/items/Weapons/sword.yml' или 'plugins/Denizen/scripts/3 Chat.dsc')");
        properties.add("path", pathProp);

        JsonObject offsetProp = new JsonObject();
        offsetProp.addProperty("type", "integer");
        offsetProp.addProperty("description", "Номер начальной строки для чтения (1-based, по умолчанию 1)");
        properties.add("offset", offsetProp);

        JsonObject limitProp = new JsonObject();
        limitProp.addProperty("type", "integer");
        limitProp.addProperty("description", "Максимальное количество строк для чтения (по умолчанию 200, максимум 2000)");
        properties.add("limit", limitProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        if (args == null) return SafeTextFile.error("INVALID_ARGUMENTS", "Arguments are required.");
        String path = ToolArgsHelper.getPath(args);
        if (path == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметр 'path' обязателен (поддерживаются path, file_path, file).");
            return result;
        }
        int offset = args.has("offset") ? Math.max(1, args.get("offset").getAsInt()) : 1;
        int limit = args.has("limit") ? Math.max(1, Math.min(2000, args.get("limit").getAsInt())) : 200;

        File file = securityManager.validateAndResolvePath(path);
        if (!file.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Файл не найден: " + path);
            return result;
        }

        if (file.isDirectory()) {
            result.addProperty("success", false);
            result.addProperty("error", "Указанный путь является директорией, а не файлом: " + path + ". Для просмотра файлов используйте инструмент 'list_directory'.");
            return result;
        }

        int targetStart = Math.max(1, offset);
        long targetEnd = (long) targetStart + limit;
        int currentLineNum = 0;
        int linesRead = 0;
        int truncatedLines = 0;
        boolean pageFull = false;
        StringBuilder numberedContent = new StringBuilder();

        SafeTextFile.Snapshot snapshot;
        Path canonical = SafeTextFile.canonical(file);
        try { synchronized (SafeTextFile.lock(canonical)) { snapshot = SafeTextFile.read(canonical); } }
        catch (SafeTextFile.FileFailure e) { return SafeTextFile.error(e); }
        result.addProperty("version", snapshot.version());
        result.addProperty("encoding", snapshot.bom() ? "UTF-8 BOM" : "UTF-8");
        result.addProperty("line_endings", snapshot.ending().name());
        try (BufferedReader reader = new BufferedReader(new StringReader(snapshot.text()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                currentLineNum++;
                if (!pageFull && currentLineNum >= targetStart && currentLineNum < targetEnd) {
                    boolean lineTruncated = line.length() > 4096;
                    String preview = lineTruncated ? line.substring(0, 4096) : line;
                    String rendered = currentLineNum + ": " + maskSensitiveLine(preview)
                            + (lineTruncated ? " … [line preview truncated; do not use as exact old_text]" : "") + "\n";
                    if (numberedContent.length() + rendered.length() > 24_000 && linesRead > 0) {
                        pageFull = true;
                    } else {
                        numberedContent.append(rendered);
                        linesRead++;
                        if (lineTruncated) truncatedLines++;
                    }
                }
            }
        }

        int totalLines = currentLineNum < 0 ? (targetStart + linesRead) : currentLineNum;
        if (totalLines == 0 && currentLineNum == 0) {
            result.addProperty("success", true);
            result.addProperty("path", path);
            result.addProperty("total_lines", 0);
            result.addProperty("content", "(файл пуст)");
            return result;
        }

        int startIdx = Math.min(targetStart, totalLines);
        int endIdx = (int) Math.min((long) targetStart + linesRead - 1, totalLines);

        result.addProperty("success", true);
        result.addProperty("path", path);
        result.addProperty("total_lines", totalLines);
        result.addProperty("offset", targetStart);
        result.addProperty("limit", limit);
        result.addProperty("lines_read", linesRead);
        if (truncatedLines > 0) result.addProperty("truncated_line_count", truncatedLines);
        result.addProperty("content", numberedContent.toString().stripTrailing());

        boolean hasMore = linesRead > 0 && (long) targetStart + linesRead <= totalLines;
        result.addProperty("has_more", hasMore);
        if (linesRead == 0) {
            result.addProperty("message", "Offset is beyond the end of the file. Total lines: " + totalLines);
        } else if (hasMore) {
            result.addProperty("next_offset", endIdx + 1);
            result.addProperty("message", "Прочитано строк " + startIdx + "-" + endIdx + " из " + totalLines + ". Для продолжения чтения вызовите read_config с offset: " + (endIdx + 1) + ".");
        } else {
            result.addProperty("message", "Прочитано строк " + startIdx + "-" + endIdx + " из " + totalLines + " (достигнут конец файла).");
        }

        return result;
    }

    /**
     * Маскирует пароли, RCON-секреты и API-ключи, чтобы они не утекали в LLM или публичный чат.
     */
    public static String maskSensitiveLine(String line) {
        if (line == null) return null;
        // Маскирование rcon.password
        line = line.replaceAll("(?i)(rcon\\.password\\s*=\\s*)(.+)", "$1[REDACTED_PASSWORD]");
        // Маскирование паролей, токенов и секретов в YAML/properties/JSON
        line = line.replaceAll("(?i)((?:password|secret|api[_-]?key|token)\\s*[:=]\\s*[\"']?)([^\"'\\r\\n\\s]+)([\"']?)", "$1[REDACTED]$3");
        return line;
    }
}
