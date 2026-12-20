package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Инструмент полнотекстового поиска содержимого внутри файлов с номерами строк и контекстом (как grep в OpenCode).
 */
public class GrepFilesTool implements AgentTool {

    private final SecurityManager securityManager;
    private final File serverRoot;

    public GrepFilesTool(SecurityManager securityManager, File serverRoot) {
        this.securityManager = securityManager;
        this.serverRoot = serverRoot;
    }

    @Override
    public String getName() {
        return "grep_files";
    }

    @Override
    public String getDescription() {
        return "Ищет фрагмент текста или регулярное выражение внутри файлов (YAML, DSC, SK, properties, JSON) с выводом точных номеров строк и контекста (как в OpenCode grep).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject pathProp = new JsonObject();
        pathProp.addProperty("type", "string");
        pathProp.addProperty("description", "Папка или конкретный файл для поиска (например, 'plugins/ExecutableItems' или 'plugins/Denizen/scripts')");
        properties.add("path", pathProp);

        JsonObject queryProp = new JsonObject();
        queryProp.addProperty("type", "string");
        queryProp.addProperty("description", "Текст или регулярное выражение для поиска");
        properties.add("query", queryProp);

        JsonObject caseProp = new JsonObject();
        caseProp.addProperty("type", "boolean");
        caseProp.addProperty("description", "Учитывать регистр (по умолчанию false)");
        properties.add("case_sensitive", caseProp);

        JsonObject contextProp = new JsonObject();
        contextProp.addProperty("type", "integer");
        contextProp.addProperty("description", "Количество строк контекста до и после совпадения (по умолчанию 1)");
        properties.add("context_lines", contextProp);

        JsonObject limitProp = new JsonObject();
        limitProp.addProperty("type", "integer");
        limitProp.addProperty("description", "Максимальное число найденных совпадений (по умолчанию 30)");
        properties.add("max_matches", limitProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        required.add("query");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String path = args.get("path").getAsString().trim();
        String query = args.get("query").getAsString();
        boolean caseSensitive = args.has("case_sensitive") && args.get("case_sensitive").getAsBoolean();
        int contextLines = args.has("context_lines") ? Math.max(0, Math.min(5, args.get("context_lines").getAsInt())) : 1;
        int maxMatches = args.has("max_matches") ? Math.max(1, Math.min(100, args.get("max_matches").getAsInt())) : 30;

        File target = securityManager.validateAndResolvePath(path);
        if (securityManager.isServerRoot(target)) {
            result.addProperty("success", false);
            result.addProperty("error", "Рекурсивный поиск из корня сервера запрещён. Укажите каталог из allowed_directories.");
            return result;
        }
        if (!target.exists()) {
            result.addProperty("success", false);
            result.addProperty("error", "Путь не найден: " + path);
            return result;
        }

        Pattern pattern;
        try {
            int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            pattern = Pattern.compile(query, flags);
        } catch (Exception e) {
            pattern = Pattern.compile(Pattern.quote(query), caseSensitive ? 0 : Pattern.CASE_INSENSITIVE);
        }

        JsonArray matchesArr = new JsonArray();
        StringBuilder formatted = new StringBuilder();
        int[] totalFound = new int[]{0};

        grepRecursive(target, pattern, contextLines, maxMatches, matchesArr, formatted, totalFound);

        result.addProperty("success", true);
        result.addProperty("query", query);
        result.addProperty("total_matches", totalFound[0]);
        result.addProperty("formatted_output", formatted.toString().stripTrailing());
        result.add("matches", matchesArr);
        result.addProperty("message", "Найдено " + totalFound[0] + " совпадений для '" + query + "'.");
        return result;
    }

    private void grepRecursive(File file, Pattern pattern, int contextLines, int limit, JsonArray outArr, StringBuilder formattedOut, int[] totalFound) {
        if (totalFound[0] >= limit) return;
        if (!file.toPath().toAbsolutePath().normalize().equals(serverRoot.toPath().toAbsolutePath().normalize())
                && !securityManager.isPathAllowed(file)) return;

        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) return;
            Arrays.sort(children, Comparator.comparing((File f) -> !f.isDirectory()).thenComparing(File::getName));
            for (File child : children) {
                if (totalFound[0] >= limit) break;
                grepRecursive(child, pattern, contextLines, limit, outArr, formattedOut, totalFound);
            }
        } else {
            // Исключаем бинарники и огромные файлы
            if (file.length() > 3 * 1024 * 1024) return;
            String name = file.getName().toLowerCase();
            if (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".gz") || name.endsWith(".dat") || name.endsWith(".png")) return;

            // Потоковое чтение: держим в памяти только скользящее окно контекста,
            // а не весь файл целиком.
            String relPath = serverRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/');
            boolean fileHeaderPrinted = false;

            Deque<String[]> beforeLines = new ArrayDeque<>(contextLines); // [номер, текст]
            int afterRemaining = 0;

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                int lineNum = 0;
                while ((line = reader.readLine()) != null) {
                    if (totalFound[0] >= limit) break;
                    lineNum++;
                    boolean matched = pattern.matcher(line).find();

                    if (matched) {
                        totalFound[0]++;
                        if (!fileHeaderPrinted) {
                            formattedOut.append("\n📁 ").append(relPath).append(":\n");
                            fileHeaderPrinted = true;
                        }

                        // Контекст «до»
                        for (String[] ctx : beforeLines) {
                            formattedOut.append("  ").append(String.format("%4d: ", Integer.parseInt(ctx[0])))
                                    .append(ReadConfigTool.maskSensitiveLine(ctx[1])).append("\n");
                        }
                        // Строка совпадения
                        formattedOut.append("> ").append(String.format("%4d: ", lineNum))
                                .append(ReadConfigTool.maskSensitiveLine(line)).append("\n");

                        JsonObject matchObj = new JsonObject();
                        matchObj.addProperty("file", relPath);
                        matchObj.addProperty("line", lineNum);
                        matchObj.addProperty("content", ReadConfigTool.maskSensitiveLine(line.trim()));
                        outArr.add(matchObj);

                        beforeLines.clear();
                        afterRemaining = contextLines;
                    } else if (afterRemaining > 0) {
                        formattedOut.append("  ").append(String.format("%4d: ", lineNum))
                                .append(ReadConfigTool.maskSensitiveLine(line)).append("\n");
                        afterRemaining--;
                    } else if (contextLines > 0) {
                        beforeLines.addLast(new String[]{String.valueOf(lineNum), line});
                        if (beforeLines.size() > contextLines) beforeLines.pollFirst();
                    }
                }
            } catch (Exception ignored) {
                return;
            }
        }
    }
}
