package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolArgsHelper;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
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
        JsonObject versionProp = new JsonObject();
        versionProp.addProperty("type", "string");
        versionProp.addProperty("description", "Optional version from read_config (or missing for creation). Rejects stale snapshots.");
        properties.add("expected_version", versionProp);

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

        File file = securityManager.validateAndResolveMutationPath(path);
        Path canonical = SafeTextFile.canonical(file);
        synchronized (SafeTextFile.lock(canonical)) {
            try {
                if (!Files.exists(canonical, LinkOption.NOFOLLOW_LINKS)) {
                    return SafeTextFile.error("FILE_NOT_FOUND", "File not found: " + path);
                }
                SafeTextFile.Snapshot existing = SafeTextFile.read(canonical);
                SafeTextFile.checkExpected(args, existing);
                SafeTextFile.requireMutable(existing);
                String normalizedContent = existing.normalized();
                String targetOld = SafeTextFile.normalize(oldText);
                String targetNew = SafeTextFile.normalize(newText);
                if (targetOld.isEmpty()) return SafeTextFile.error("INVALID_ARGUMENTS", "old_text must not be empty.");

                String matchToReplace = null;

                if (normalizedContent.contains(targetOld)) {
                    matchToReplace = targetOld;
                } else {
                    // 2. Пробуем убрать префиксы номеров строк (например "12: ")
                    String strippedOld = targetOld.replaceAll("(?m)^\\s*\\d+:\\s*", "");
                    if (!strippedOld.isEmpty() && normalizedContent.contains(strippedOld)) {
                        matchToReplace = strippedOld;
                    } else {
                        // 3. Умный поиск с толерантностью к табам и пробелам (Fuzzy Whitespace Match)
                        matchToReplace = findFuzzyWhitespaceMatch(normalizedContent, targetOld);
                        if (matchToReplace == null && !strippedOld.isEmpty() && !strippedOld.equals(targetOld)) {
                            matchToReplace = findFuzzyWhitespaceMatch(normalizedContent, strippedOld);
                        }
                    }
                }

                if (matchToReplace == null || matchToReplace.isEmpty()) {
                    String hint = findClosestLineSnippet(normalizedContent, targetOld);
                    return SafeTextFile.error("OLD_TEXT_NOT_FOUND", "Fragment old_text not found in current file. Read the relevant lines again before retrying."
                            + (hint != null ? " Closest line number: " + hint : ""));
                }

                int matches = countOccurrences(normalizedContent, matchToReplace);
                if (matches > 1 && !replaceAll) {
                    return SafeTextFile.error("AMBIGUOUS_MATCH", "old_text occurs " + matches
                            + " times. Supply a larger unique fragment, or explicitly use replace_all if intended.");
                }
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

                byte[] bytes = SafeTextFile.encode(existing, updatedContent);
                JsonObject syntaxError = ValidateArtifactTool.prospectiveSyntaxError(canonical, bytes);
                if (syntaxError != null) return syntaxError;
                SafeTextFile.assertUnchanged(canonical, existing);
                File backup = backupManager.createBackup(file);
                SafeTextFile.replace(canonical, existing, bytes);
                result.addProperty("success", true);
                result.addProperty("write_committed", true);
                result.addProperty("path", path);
                result.addProperty("version", SafeTextFile.digest(bytes));
                result.addProperty("replacements_count", replacementsCount);
                if (backup != null) result.addProperty("backup_file", backup.getName());
                ReloadResult.record(args, result, commandDispatcher);
                result.addProperty("message", "File edited atomically; replacements: " + replacementsCount + ". Reload result is separate.");
            } catch (SafeTextFile.FileFailure e) { return SafeTextFile.error(e); }
        }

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
            return Integer.toString(bestIndex + 1);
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
