package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bukkit.configuration.file.YamlConfiguration;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.bukkit.configuration.InvalidConfigurationException;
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

        JsonObject versionProp = new JsonObject();
        versionProp.addProperty("type", "string");
        versionProp.addProperty("description", "Optional version returned by read_config; stale writes are refused.");
        properties.add("expected_version", versionProp);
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
        if (args == null) return SafeTextFile.error("INVALID_ARGUMENT", "Expected arguments.");
        String path = ToolArgsHelper.getPath(args);
        if (path == null || path.isBlank() || !args.has("key") || !args.get("key").isJsonPrimitive()
                || !args.has("value")) {
            return SafeTextFile.error("INVALID_ARGUMENT", "path, key and value are required.");
        }
        String key = args.get("key").getAsString();
        if (key.isBlank() || key.startsWith(".") || key.endsWith(".") || key.contains("..")) {
            return SafeTextFile.error("INVALID_ARGUMENT", "Expected a non-empty dotted YAML key.");
        }
        JsonElement element = args.get("value");
        File file = securityManager.validateAndResolveMutationPath(path);
        Path canonical = SafeTextFile.canonical(file);
        synchronized (SafeTextFile.lock(canonical)) {
            try {
                if (!Files.exists(canonical)) return SafeTextFile.error("FILE_NOT_FOUND", "File not found.");
                SafeTextFile.Snapshot snapshot = SafeTextFile.read(canonical);
                SafeTextFile.checkExpected(args, snapshot);
                SafeTextFile.requireMutable(snapshot);

                // Reject malformed original YAML, including duplicate keys, BEFORE taking a backup or writing anything.
                YamlConfiguration expected = new YamlConfiguration();
                strictParse(snapshot.normalized());
                expected.loadFromString(snapshot.normalized());
                Object parsed = parseValue(element);
                expected.set(key, parsed);
                String rewritten = expected.saveToString();
                Object targetDocument = strictParse(rewritten);
                String candidate = rewritten;
                boolean textual = false;
                Path stage = Files.createTempFile("mattik-yaml-", ".tmp");
                try {
                    Files.writeString(stage, snapshot.normalized());
                    if (YamlTextPatcher.patchScalar(stage.toFile(), key, element)) {
                        String patched = SafeTextFile.read(stage).normalized();
                        try {
                            // The old textual patcher searches by indentation and can match the wrong
                            // sibling or misquote a scalar. Only use its result if the entire parsed
                            // document equals the expected mutation.
                            if (Objects.equals(strictParse(patched), targetDocument)) {
                                candidate = patched;
                                if (!snapshot.normalized().endsWith("\n") && candidate.endsWith("\n")) {
                                    candidate = candidate.substring(0, candidate.length() - 1);
                                }
                                textual = true;
                            }
                        } catch (RuntimeException ignored) {
                            // A malformed textual candidate is never used.
                        }
                    }
                } finally {
                    Files.deleteIfExists(stage);
                }
                byte[] bytes = SafeTextFile.encode(snapshot, candidate);
                SafeTextFile.assertUnchanged(canonical, snapshot);
                File backup = backupManager.createBackup(file);
                SafeTextFile.replace(canonical, snapshot, bytes);

                JsonObject result = new JsonObject();
                result.addProperty("success", true);
                result.addProperty("write_committed", true);
                result.addProperty("path", path);
                result.addProperty("key", key);
                result.addProperty("version", SafeTextFile.digest(bytes));
                result.addProperty("formatted", textual ? "textual" : "rewritten");
                if (backup != null) result.addProperty("backup_file", backup.getName());
                return result;
            } catch (SafeTextFile.FileFailure e) {
                return SafeTextFile.error(e);
            } catch (InvalidConfigurationException | RuntimeException e) {
                return SafeTextFile.error("INVALID_YAML", "Invalid YAML or unsupported value; no mutation performed.");
            }
        }
    }

    private static Object strictParse(String text) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Object value = new Yaml(new SafeConstructor(options)).load(text);
        if (value != null && !(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Expected a YAML mapping.");
        }
        return value;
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
