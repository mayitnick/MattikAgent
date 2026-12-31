package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Инструмент для инспекции содержимого архивов (датапаки .zip, плагины .jar).
 * Позволяет просматривать список файлов внутри архива и читать текстовые файлы
 * (pack.mcmeta, функции, рецепты, plugin.yml, конфиги по умолчанию).
 */
public class InspectArchiveTool implements AgentTool {

    private final SecurityManager securityManager;

    public InspectArchiveTool(SecurityManager securityManager) {
        this.securityManager = securityManager;
    }

    @Override
    public String getName() {
        return "inspect_archive";
    }

    @Override
    public String getDescription() {
        return "Исследует содержимое ZIP-архивов и JAR-файлов (датапаки в world/datapacks, JAR-плагины в plugins). " +
                "Позволяет получить список файлов внутри архива ('list') или прочитать конкретный текстовый файл из архива ('read') " +
                "(например: pack.mcmeta, *.mcfunction, plugin.yml, встроенный config.yml).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к архиву (например: 'world/datapacks/terralith.zip' или 'plugins/Essentials.jar')");
        properties.add("archive_path", pathProp);

        JsonObject actionProp = new JsonObject();
        actionProp.addProperty("type", "string");
        actionProp.addProperty("description", "Действие: 'list' (список файлов в архиве) или 'read' (прочитать текстовый файл из архива). По умолчанию: 'list'.");
        properties.add("action", actionProp);

        JsonObject entryProp = new JsonObject();
        entryProp.addProperty("type", "string");
        entryProp.addProperty("description", "Путь к файлу внутри архива для действия 'read' (например: 'pack.mcmeta', 'plugin.yml', 'data/minecraft/tags/functions/load.json')");
        properties.add("entry_path", entryProp);

        JsonObject filterProp = new JsonObject();
        filterProp.addProperty("type", "string");
        filterProp.addProperty("description", "Необязательный фильтр для действия 'list' (например: '.json', '.mcfunction', 'pack.mcmeta')");
        properties.add("filter", filterProp);

        schema.add("properties", properties);

        JsonArray required = new JsonArray();
        required.add("archive_path");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) {
        JsonObject response = new JsonObject();

        String archivePath = null;
        for (String k : List.of("archive_path", "archivePath", "archive", "path", "file_path", "file")) {
            if (args.has(k) && !args.get(k).isJsonNull() && !args.get(k).getAsString().isBlank()) {
                archivePath = args.get(k).getAsString().trim();
                break;
            }
        }

        if (archivePath == null) {
            response.addProperty("success", false);
            response.addProperty("error", "Параметр 'archive_path' обязателен (поддерживаются archive_path, archive, path)!");
            return response;
        }

        String action = args.has("action") ? args.get("action").getAsString().trim().toLowerCase() : "list";
        String filter = args.has("filter") ? args.get("filter").getAsString().trim().toLowerCase() : "";

        String entryPath = "";
        for (String k : List.of("entry_path", "entryPath", "entry", "file_inside", "target")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                entryPath = args.get(k).getAsString().trim();
                break;
            }
        }

        try {
            File file = securityManager.validateAndResolvePath(archivePath);
            if (!file.exists() || !file.isFile()) {
                response.addProperty("success", false);
                response.addProperty("error", "Файл архива не найден: " + archivePath);
                return response;
            }

            try (ZipFile zip = new ZipFile(file, StandardCharsets.UTF_8)) {
                if ("read".equals(action)) {
                    if (entryPath.isBlank()) {
                        response.addProperty("success", false);
                        response.addProperty("error", "Для действия 'read' необходимо указать 'entry_path' (путь к файлу внутри архива)!");
                        return response;
                    }

                    ZipEntry targetEntry = zip.getEntry(entryPath);
                    if (targetEntry == null && entryPath.startsWith("/")) {
                        targetEntry = zip.getEntry(entryPath.substring(1));
                    }

                    if (targetEntry == null) {
                        response.addProperty("success", false);
                        response.addProperty("error", "Файл '" + entryPath + "' не найден внутри архива " + archivePath);
                        return response;
                    }

                    if (targetEntry.isDirectory()) {
                        response.addProperty("success", false);
                        response.addProperty("error", "'" + entryPath + "' является директорией, а не файлом.");
                        return response;
                    }

                    try (InputStream is = zip.getInputStream(targetEntry);
                         BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        int lineCount = 0;
                        boolean hasMore = false;
                        while ((line = reader.readLine()) != null) {
                            lineCount++;
                            if (lineCount <= 300) {
                                sb.append(lineCount).append(": ").append(line).append("\n");
                            } else {
                                hasMore = true;
                                break;
                            }
                        }
                        response.addProperty("success", true);
                        response.addProperty("archive", archivePath);
                        response.addProperty("entry", entryPath);
                        response.addProperty("content", sb.toString());
                        if (hasMore) {
                            response.addProperty("warning", "Показаны первые 300 строк файла из архива (чтение ограничено для безопасности)");
                        }
                        return response;
                    }

                } else {
                    // action == 'list'
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    JsonArray filesList = new JsonArray();
                    int count = 0;
                    boolean truncated = false;
                    while (entries.hasMoreElements()) {
                        ZipEntry e = entries.nextElement();
                        String name = e.getName();
                        if (filter.isBlank() || name.toLowerCase().contains(filter)) {
                            if (count < 80) {
                                JsonObject item = new JsonObject();
                                item.addProperty("name", name);
                                item.addProperty("is_dir", e.isDirectory());
                                if (!e.isDirectory()) {
                                    item.addProperty("size", e.getSize());
                                }
                                filesList.add(item);
                            } else {
                                truncated = true;
                            }
                            count++;
                        }
                    }
                    response.addProperty("success", true);
                    response.addProperty("archive", archivePath);
                    response.addProperty("total_found", count);
                    if (truncated) {
                        response.addProperty("truncated", true);
                        response.addProperty("message", "Показано первых 80 элементов из " + count + ". Используйте параметр 'filter' для точечного поиска.");
                    }
                    response.add("entries", filesList);
                    return response;
                }
            }

        } catch (SecurityException se) {
            response.addProperty("success", false);
            response.addProperty("error_code", "SecurityException");
            response.addProperty("error", "Отказ безопасности: " + se.getMessage());
            return response;
        } catch (Exception e) {
            response.addProperty("success", false);
            response.addProperty("error", "Ошибка при работе с архивом: " + e.getMessage());
            return response;
        }
    }
}
