package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Инструмент точечной замены текста в файлах с поддержкой reload_command
 * и умной подсказкой ближайших строк при опечатках.
 */
public class EditFileTool implements AgentTool {

    private final SecurityManager securityManager;
    private final BackupManager backupManager;
    private final ServerCommandDispatcher commandDispatcher;

    public EditFileTool(SecurityManager securityManager, BackupManager backupManager) {
        this(securityManager, backupManager, null);
    }

    public EditFileTool(SecurityManager securityManager, BackupManager backupManager, ServerCommandDispatcher commandDispatcher) {
        this.securityManager = securityManager;
        this.backupManager = backupManager;
        this.commandDispatcher = commandDispatcher;
    }

    @Override
    public String getName() {
        return "edit_file";
    }

    @Override
    public String getDescription() {
        return "Точечно заменяет фрагмент текста в файле (найти точный old_text и заменить на new_text) с автоматическим бэкапом. Поддерживает параметр 'reload_command' для мгновенной перезагрузки плагина за один шаг!";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Относительный путь к файлу (например: 'plugins/Denizen/scripts/3 Chat.dsc')");
        properties.add("path", pathProp);

        JsonObject oldProp = new JsonObject();
        oldProp.addProperty("type", "string");
        oldProp.addProperty("description", "Точный фрагмент исходного текста, который необходимо заменить");
        properties.add("old_text", oldProp);

        JsonObject newProp = new JsonObject();
        newProp.addProperty("type", "string");
        newProp.addProperty("description", "Новый текст, который встанет на место old_text");
        properties.add("new_text", newProp);

        JsonObject allProp = new JsonObject();
        allProp.addProperty("type", "boolean");
        allProp.addProperty("description", "Заменить все вхождения (true) или только первое точное совпадение (false). По умолчанию false.");
        properties.add("replace_all", allProp);

        JsonObject reloadProp = new JsonObject();
        reloadProp.addProperty("type", "string");
        reloadProp.addProperty("description", "Опционально: консольная команда сервера для мгновенной перезагрузки (например, 'ei reload' или 'sk reload autodrop'). Если указана, инструмент сразу выполнит команду и вернет результат в одном шаге!");
        properties.add("reload_command", reloadProp);

        schema.add("properties", properties);

        JsonArray required = new JsonArray();
        required.add("path");
        required.add("old_text");
        required.add("new_text");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();

        if (args == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Аргументы вызова отсутствуют.");
            return result;
        }

        String path = ToolArgsHelper.getPath(args);
        String oldText = ToolArgsHelper.getOldText(args);
        String newText = ToolArgsHelper.getNewText(args);

        boolean replaceAll = args.has("replace_all") && args.get("replace_all").getAsBoolean();

        if (path == null || path.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметр 'path' обязателен (поддерживаются path, file_path, file).");
            return result;
        }

        if (oldText == null || newText == null) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметры 'old_text' и 'new_text' обязательны.");
            return result;
        }

        File file = securityManager.validateAndResolvePath(path);
        if (!file.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Файл не найден: " + path);
            return result;
        }

        if (file.isDirectory()) {
            result.addProperty("success", false);
            result.addProperty("error", "Указан путь к директории, а не файлу: " + path);
            return result;
        }

        String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);

        // 1. Нормализация переводов строк
        String normalizedContent = content.replace("\r\n", "\n");
        String targetOld = oldText.replace("\r\n", "\n");
        String targetNew = newText.replace("\r\n", "\n");

        String matchToReplace = null;

        if (normalizedContent.contains(targetOld)) {
            matchToReplace = targetOld;
        } else {
            // 2. Пробуем убрать префиксы номеров строк (например "12: ")
            String strippedOld = targetOld.replaceAll("(?m)^\\s*\\d+:\\s*", "");
            if (normalizedContent.contains(strippedOld)) {
                matchToReplace = strippedOld;
            } else {
                // 3. Умный поиск с толерантностью к табам и пробелам (Fuzzy Whitespace Match)
                matchToReplace = findFuzzyWhitespaceMatch(normalizedContent, targetOld);
                if (matchToReplace == null && !strippedOld.equals(targetOld)) {
                    matchToReplace = findFuzzyWhitespaceMatch(normalizedContent, strippedOld);
                }
            }
        }

        if (matchToReplace == null) {
            String hint = findClosestLineSnippet(normalizedContent, targetOld);
            result.addProperty("success", false);
            result.addProperty("error", "Фрагмент old_text не найден в файле '" + path + "'." +
                    (hint != null ? " Ближайший похожий фрагмент в файле на " + hint : "") +
                    ". Совет: при сложных правках используйте 'write_config' для чистой перезаписи.");
            return result;
        }

        // Создаем резервную копию перед изменением
        File backup = backupManager.createBackup(file);

        String updatedContent;
        int replacementsCount;

        if (replaceAll) {
            replacementsCount = countOccurrences(normalizedContent, matchToReplace);
            updatedContent = normalizedContent.replace(matchToReplace, targetNew);
        } else {
            replacementsCount = 1;
            int index = normalizedContent.indexOf(matchToReplace);
            updatedContent = normalizedContent.substring(0, index) + targetNew + normalizedContent.substring(index + matchToReplace.length());
        }

        Files.writeString(file.toPath(), updatedContent, StandardCharsets.UTF_8);

        result.addProperty("success", true);
        result.addProperty("path", path);
        result.addProperty("replacements_count", replacementsCount);
        if (backup != null) {
            result.addProperty("backup_file", backup.getName());
        }

        // Турбо-действие: мгновенная перезагрузка
        if (args.has("reload_command") && !args.get("reload_command").isJsonNull()) {
            String reloadCmd = args.get("reload_command").getAsString().trim();
            if (reloadCmd.startsWith("/")) reloadCmd = reloadCmd.substring(1);

            if (!reloadCmd.isEmpty() && commandDispatcher != null) {
                try {
                    String reloadOutput = commandDispatcher.dispatch(reloadCmd);
                    result.addProperty("reload_executed", true);
                    result.addProperty("reload_command", reloadCmd);
                    result.addProperty("reload_output", reloadOutput.isEmpty() ? "(выполнено без вывода)" : reloadOutput);
                } catch (Exception e) {
                    result.addProperty("reload_executed", false);
                    result.addProperty("reload_error", "Ошибка при выполнении reload_command: " + e.getMessage());
                }
            }
        }

        result.addProperty("message", "Успешно заменено фрагментов: " + replacementsCount + " в '" + path + "'." +
                (backup != null ? " Бэкап сохранен в " + backup.getName() : "") +
                (result.has("reload_output") ? " [Reload: " + result.get("reload_output").getAsString() + "]" : ""));

        return result;
    }

    private String findFuzzyWhitespaceMatch(String content, String targetOld) {
        String[] contentLines = content.split("\n", -1);
        String[] targetLines = targetOld.split("\n", -1);

        if (targetLines.length == 0 || contentLines.length < targetLines.length) {
            return null;
        }

        int targetStart = 0;
        while (targetStart < targetLines.length && targetLines[targetStart].isBlank()) targetStart++;
        int targetEnd = targetLines.length;
        while (targetEnd > targetStart && targetLines[targetEnd - 1].isBlank()) targetEnd--;

        int targetLen = targetEnd - targetStart;
        if (targetLen == 0) return null;

        String[] cleanTarget = new String[targetLen];
        for (int i = 0; i < targetLen; i++) {
            cleanTarget[i] = normalizeLine(targetLines[targetStart + i]);
        }

        List<Integer> matchIndices = new ArrayList<>();

        for (int i = 0; i <= contentLines.length - targetLen; i++) {
            boolean matched = true;
            for (int j = 0; j < targetLen; j++) {
                if (!normalizeLine(contentLines[i + j]).equals(cleanTarget[j])) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                matchIndices.add(i);
            }
        }

        if (matchIndices.size() == 1) {
            int startLine = matchIndices.get(0);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < targetLen; i++) {
                sb.append(contentLines[startLine + i]);
                if (i < targetLen - 1) {
                    sb.append("\n");
                }
            }
            return sb.toString();
        }

        return null;
    }

    private String findClosestLineSnippet(String content, String targetOld) {
        String[] lines = content.split("\n", -1);
        String[] targetLines = targetOld.split("\n", -1);
        String targetFirst = "";
        for (String tl : targetLines) {
            if (!tl.isBlank()) {
                targetFirst = normalizeLine(tl);
                break;
            }
        }
        if (targetFirst.isEmpty()) return null;

        int bestIndex = -1;
        double bestSim = 0.0;

        for (int i = 0; i < lines.length; i++) {
            String l = normalizeLine(lines[i]);
            if (l.isEmpty()) continue;
            double sim = calculateSimilarity(l, targetFirst);
            if (sim > bestSim && sim >= 0.45) {
                bestSim = sim;
                bestIndex = i;
            }
        }

        if (bestIndex != -1) {
            return "строке " + (bestIndex + 1) + ": '" + lines[bestIndex].stripTrailing() + "'";
        }
        return null;
    }

    private double calculateSimilarity(String s1, String s2) {
        if (s1.equals(s2)) return 1.0;
        int matches = 0;
        String[] words1 = s1.split("\\s+");
        String[] words2 = s2.split("\\s+");
        for (String w1 : words1) {
            for (String w2 : words2) {
                if (w1.equalsIgnoreCase(w2) && w1.length() > 2) {
                    matches++;
                    break;
                }
            }
        }
        int max = Math.max(words1.length, words2.length);
        return max > 0 ? (double) matches / max : 0;
    }

    private String normalizeLine(String line) {
        if (line == null) return "";
        return line.replace("\t", "    ").stripTrailing();
    }

    private int countOccurrences(String text, String find) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(find, idx)) != -1) {
            count++;
            idx += find.length();
        }
        return count;
    }
}
