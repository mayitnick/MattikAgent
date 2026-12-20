package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bukkit.configuration.file.YamlConfiguration;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Точечный патч параметров в YAML файлах с автоматическим резервным копированием.
 */
public class PatchYamlConfigTool implements AgentTool {

    private final SecurityManager securityManager;
    private final BackupManager backupManager;

    public PatchYamlConfigTool(SecurityManager securityManager, BackupManager backupManager) {
        this.securityManager = securityManager;
        this.backupManager = backupManager;
    }

    @Override
    public String getName() {
        return "patch_yaml_config";
    }

    @Override
    public String getDescription() {
        return "Точечно изменяет значение ключа в YAML файле (например, path='plugins/Essentials/config.yml', key='teleport-cooldown', value=5). Автоматически делает бэкап.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к YAML файлу");
        properties.add("path", pathProp);

        JsonObject keyProp = new JsonObject();
        keyProp.addProperty("type", "string");
        keyProp.addProperty("description", "Ключ настройки в синтаксисе точки (например: 'settings.spawn.radius')");
        properties.add("key", keyProp);

        JsonObject valProp = new JsonObject();
        valProp.addProperty("type", "string");
        valProp.addProperty("description", "Новое значение (число, строка, boolean или JSON)");
        properties.add("value", valProp);

        schema.add("properties", properties);

        com.google.gson.JsonArray required = new com.google.gson.JsonArray();
        required.add("path");
        required.add("key");
        required.add("value");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String path = ToolArgsHelper.getPath(args);
        if (path == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметр 'path' обязателен (поддерживаются path, file_path, file).");
            return result;
        }
        String key = args.has("key") ? args.get("key").getAsString() : null;
        if (key == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметр 'key' обязателен.");
            return result;
        }
        JsonElement valElem = args.get("value");

        File file = securityManager.validateAndResolvePath(path);
        if (!file.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Файл не существует: " + path);
            return result;
        }

        // Создаем резервную копию
        File backup = backupManager.createBackup(file);

        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        Object parsedValue = parseValue(valElem);
        Object oldValue = yaml.get(key);

        // Сначала пробуем точечный текстовый патч: сохраняет комментарии и форматирование.
        boolean patchedTextually = tryPatchYamlText(file, key, valElem);
        if (!patchedTextually) {
            yaml.set(key, parsedValue);
            yaml.save(file);
        }

        result.addProperty("success", true);
        result.addProperty("path", path);
        result.addProperty("key", key);
        result.addProperty("old_value", String.valueOf(oldValue));
        result.addProperty("new_value", String.valueOf(parsedValue));
        result.addProperty("formatted", patchedTextually ? "textual" : "rewritten");
        if (backup != null) {
            result.addProperty("backup_file", backup.getName());
        }

        return result;
    }

    /**
     * Точечно заменяет значение простого ключа в тексте YAML, не трогая комментарии
     * и остальное форматирование. Возвращает true, если замена сделана.
     */
    private boolean tryPatchYamlText(File file, String keyPath, JsonElement valElem) {
        if (keyPath == null || keyPath.isBlank() || valElem == null || valElem.isJsonNull()) return false;
        if (valElem.isJsonObject() || valElem.isJsonArray()) return false;
        String newValueText = scalarToYamlText(valElem);
        if (newValueText == null) return false;

        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(file.toPath(), StandardCharsets.UTF_8));
            String[] parts = keyPath.split("\\.");
            int searchFrom = 0;

            for (int partIdx = 0; partIdx < parts.length; partIdx++) {
                String part = parts[partIdx].trim();
                String expectedIndent = "  ".repeat(partIdx);
                boolean isLast = partIdx == parts.length - 1;
                int found = -1;

                for (int i = searchFrom; i < lines.size(); i++) {
                    String raw = lines.get(i);
                    String stripped = raw.stripLeading();
                    int indent = raw.length() - stripped.length();
                    if (!stripped.startsWith(part + ":") && !stripped.startsWith(part + " :")) continue;
                    if (indent != partIdx * 2) continue;
                    found = i;
                    break;
                }
                if (found < 0) return false;

                if (isLast) {
                    String raw = lines.get(found);
                    String stripped = raw.stripLeading();
                    int indent = raw.length() - stripped.length();
                    int colon = stripped.indexOf(':');
                    String rest = stripped.substring(colon + 1);
                    // Сохраняем возможный комментарий после значения
                    String comment = "";
                    int commentIdx = rest.indexOf('#');
                    if (commentIdx >= 0) {
                        comment = " " + rest.substring(commentIdx).trim();
                    }
                    lines.set(found, " ".repeat(indent) + part + ": " + newValueText + comment);
                    Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
                    return true;
                }
                searchFrom = found + 1;
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private String scalarToYamlText(JsonElement elem) {
        if (elem.isJsonPrimitive()) {
            var prim = elem.getAsJsonPrimitive();
            if (prim.isBoolean() || prim.isNumber()) return prim.getAsString();
            String s = prim.getAsString();
            if (s.isEmpty() || s.contains(": ") || s.contains(" #") || s.startsWith("-") || s.startsWith("@") || s.startsWith("`")) {
                return "\"" + s.replace("\"", "\\\"") + "\"";
            }
            return s;
        }
        return null;
    }

    private Object parseValue(JsonElement elem) {
        if (elem == null || elem.isJsonNull()) return null;
        if (elem.isJsonPrimitive()) {
            var prim = elem.getAsJsonPrimitive();
            if (prim.isBoolean()) return prim.getAsBoolean();
            if (prim.isNumber()) {
                String numStr = prim.getAsString();
                if (numStr.contains(".") || numStr.contains("e") || numStr.contains("E")) return prim.getAsDouble();
                return prim.getAsLong();
            }
            String str = prim.getAsString();
            if ("true".equalsIgnoreCase(str)) return true;
            if ("false".equalsIgnoreCase(str)) return false;
            try {
                if (str.contains(".")) return Double.parseDouble(str);
                return Long.parseLong(str);
            } catch (NumberFormatException ignored) {}
            return str;
        }
        if (elem.isJsonArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonElement item : elem.getAsJsonArray()) {
                list.add(parseValue(item));
            }
            return list;
        }
        if (elem.isJsonObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> entry : elem.getAsJsonObject().entrySet()) {
                map.put(entry.getKey(), parseValue(entry.getValue()));
            }
            return map;
        }
        return elem.toString();
    }
}
