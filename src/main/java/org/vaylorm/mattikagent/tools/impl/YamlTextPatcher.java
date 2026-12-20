package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonElement;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Точечный текстовый патч простых скаляров в YAML: заменяет значение ключа,
 * не переписывая файл целиком (сохраняет комментарии, порядок и форматирование).
 */
public final class YamlTextPatcher {

    private YamlTextPatcher() {
    }

    /**
     * Заменяет значение простого ключа (по пути через точку) в тексте YAML.
     * Поддерживаются только строковые/числовые/булевы скаляры.
     *
     * @return true, если замена выполнена; false — если структура не найдена или ключ сложный.
     */
    public static boolean patchScalar(File file, String keyPath, JsonElement valElem) {
        if (file == null || keyPath == null || keyPath.isBlank()) return false;
        if (valElem == null || valElem.isJsonNull()) return false;
        if (valElem.isJsonObject() || valElem.isJsonArray()) return false;
        String newValueText = scalarToYamlText(valElem);
        if (newValueText == null) return false;

        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(file.toPath(), StandardCharsets.UTF_8));
            String[] parts = keyPath.split("\\.");
            int searchFrom = 0;

            for (int partIdx = 0; partIdx < parts.length; partIdx++) {
                String part = parts[partIdx].trim();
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

    private static String scalarToYamlText(JsonElement elem) {
        if (!elem.isJsonPrimitive()) return null;
        var prim = elem.getAsJsonPrimitive();
        if (prim.isBoolean() || prim.isNumber()) return prim.getAsString();
        String s = prim.getAsString();
        if (s.isEmpty() || s.contains(": ") || s.contains(" #") || s.startsWith("-") || s.startsWith("@") || s.startsWith("`")) {
            return "\"" + s.replace("\"", "\\\"") + "\"";
        }
        return s;
    }
}
