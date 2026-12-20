package org.vaylorm.mattikagent.tools;

import com.google.gson.JsonObject;

import java.util.List;

/**
 * Утилита для толерантного извлечения параметров инструментов с поддержкой распространенных алиасов LLM
 * (например, path / file_path / filePath / file).
 */
public final class ToolArgsHelper {

    private ToolArgsHelper() {}

    private static final List<String> PATH_KEYS = List.of(
            "path", "file_path", "filePath", "file", "filepath", "target_path", "targetPath", "target"
    );

    private static final List<String> CONTENT_KEYS = List.of(
            "content", "text", "body", "data"
    );

    private static final List<String> OLD_TEXT_KEYS = List.of(
            "old_text", "oldText", "old_string", "oldString", "search", "find", "target"
    );

    private static final List<String> NEW_TEXT_KEYS = List.of(
            "new_text", "newText", "new_string", "newString", "replace", "replacement", "content"
    );

    public static String getPath(JsonObject args) {
        if (args == null) return null;
        for (String key : PATH_KEYS) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                String val = args.get(key).getAsString().trim();
                if (!val.isBlank()) return val;
            }
        }
        return null;
    }

    public static String getContent(JsonObject args) {
        if (args == null) return null;
        for (String key : CONTENT_KEYS) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                return args.get(key).getAsString();
            }
        }
        return null;
    }

    public static String getOldText(JsonObject args) {
        if (args == null) return null;
        for (String key : OLD_TEXT_KEYS) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                return args.get(key).getAsString();
            }
        }
        return null;
    }

    public static String getNewText(JsonObject args) {
        if (args == null) return null;
        for (String key : NEW_TEXT_KEYS) {
            if (args.has(key) && !args.get(key).isJsonNull()) {
                return args.get(key).getAsString();
            }
        }
        return null;
    }
}
