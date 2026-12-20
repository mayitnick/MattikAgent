package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.tools.AgentTool;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.zip.GZIPInputStream;

public class GetServerLogsTool implements AgentTool {

    private final File serverRoot;
    private final AgentConfig config;

    public GetServerLogsTool(File serverRoot, AgentConfig config) {
        if (serverRoot == null) {
            serverRoot = new File(".").getAbsoluteFile();
        }
        this.serverRoot = serverRoot;
        this.config = config;
    }

    @Override
    public String getName() {
        return "get_server_logs";
    }

    @Override
    public String getDescription() {
        return "Читает строки серверного журнала (logs/latest.log или архивные *.log.gz) для диагностики ошибок, варнингов и анализа действий игроков. " +
                "Поддерживает чтение запакованных логов .gz, фильтрацию по ключевым словам (query) и просмотр списка доступных файлов журналов (list_files).";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject linesProp = new JsonObject();
        linesProp.addProperty("type", "integer");
        linesProp.addProperty("description", "Количество последних строк журнала для чтения (по умолчанию 50, максимум " + config.getMaxLogLines() + ")");
        properties.add("lines", linesProp);

        JsonObject fileProp = new JsonObject();
        fileProp.addProperty("type", "string");
        fileProp.addProperty("description", "Имя файла лога в папке logs/ (например: 'latest.log' или '2026-10-22-4.log.gz'). По умолчанию: 'latest.log'.");
        properties.add("log_file", fileProp);

        JsonObject queryProp = new JsonObject();
        queryProp.addProperty("type", "string");
        queryProp.addProperty("description", "Необязательный поисковый запрос (фильтр) для поиска конкретных ошибок, ников игроков или команд в логах.");
        properties.add("query", queryProp);

        JsonObject listProp = new JsonObject();
        listProp.addProperty("type", "boolean");
        listProp.addProperty("description", "Если true, возвращает список доступных файлов логов в папке logs/ с их размерами и датами.");
        properties.add("list_files", listProp);

        schema.add("properties", properties);
        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        File logsDir = new File(serverRoot, "logs");

        // Режим вывода списка файлов логов
        if (args.has("list_files") && args.get("list_files").getAsBoolean()) {
            if (!logsDir.exists() || !logsDir.isDirectory()) {
                result.addProperty("success", false);
                result.addProperty("error", "Папка logs/ не найдена.");
                return result;
            }

            File[] files = logsDir.listFiles();
            if (files == null) files = new File[0];
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());

            JsonArray fileList = new JsonArray();
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            int count = 0;
            for (File f : files) {
                if (f.isFile() && (f.getName().endsWith(".log") || f.getName().endsWith(".log.gz"))) {
                    JsonObject fi = new JsonObject();
                    fi.addProperty("name", f.getName());
                    fi.addProperty("size_kb", f.length() / 1024);
                    fi.addProperty("modified", sdf.format(new Date(f.lastModified())));
                    fileList.add(fi);
                    count++;
                    if (count >= 20) break;
                }
            }

            result.addProperty("success", true);
            result.addProperty("total_files", count);
            result.add("files", fileList);
            return result;
        }

        int requestedLines = 50;
        if (args.has("lines") && !args.get("lines").isJsonNull()) {
            requestedLines = Math.min(config.getMaxLogLines(), Math.max(1, args.get("lines").getAsInt()));
        }

        String logFileName = "latest.log";
        if (args.has("log_file") && !args.get("log_file").isJsonNull() && !args.get("log_file").getAsString().isBlank()) {
            logFileName = args.get("log_file").getAsString().trim();
            // Предотвращение path traversal внутри папки логов
            if (logFileName.contains("/") || logFileName.contains("\\") || logFileName.contains("..")) {
                result.addProperty("success", false);
                result.addProperty("error", "Указывайте только имя файла внутри папки logs/ (без путей).");
                return result;
            }
        }

        File logFile = new File(logsDir, logFileName);
        if (!logFile.exists() || !logFile.isFile()) {
            result.addProperty("success", false);
            result.addProperty("error", "Файл логов logs/" + logFileName + " не найден.");
            return result;
        }

        String query = args.has("query") && !args.get("query").isJsonNull() ? args.get("query").getAsString().trim().toLowerCase() : "";

        List<String> collectedLines;

        if (logFileName.endsWith(".gz")) {
            // Чтение архивированного лога GZ
            collectedLines = readGzipLog(logFile, requestedLines, query);
        } else if (!query.isBlank()) {
            // Чтение обычного лога с поиском по запросу
            collectedLines = searchInLog(logFile, requestedLines, query);
        } else {
            // Чтение хвоста обычного лога
            collectedLines = readTailLines(logFile, requestedLines);
        }

        JsonArray array = new JsonArray();
        for (String line : collectedLines) {
            array.add(line);
        }

        result.addProperty("success", true);
        result.addProperty("log_file", logFileName);
        result.addProperty("lines_count", collectedLines.size());
        if (!query.isBlank()) {
            result.addProperty("filtered_by", query);
        }
        result.add("logs", array);
        return result;
    }

    private List<String> readGzipLog(File file, int maxLines, String query) throws Exception {
        Deque<String> buffer = new ArrayDeque<>(maxLines);
        try (InputStream fis = new FileInputStream(file);
             GZIPInputStream gzis = new GZIPInputStream(fis);
             BufferedReader reader = new BufferedReader(new InputStreamReader(gzis, StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (query.isBlank() || line.toLowerCase().contains(query)) {
                    if (buffer.size() >= maxLines) {
                        buffer.removeFirst();
                    }
                    buffer.addLast(line);
                }
            }
        }
        return new ArrayList<>(buffer);
    }

    private List<String> searchInLog(File file, int maxLines, String query) throws Exception {
        Deque<String> buffer = new ArrayDeque<>(maxLines);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.toLowerCase().contains(query)) {
                    if (buffer.size() >= maxLines) {
                        buffer.removeFirst();
                    }
                    buffer.addLast(line);
                }
            }
        }
        return new ArrayList<>(buffer);
    }

    private List<String> readTailLines(File file, int maxLines) throws Exception {
        List<String> lines = new ArrayList<>();
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long fileLength = raf.length();
            if (fileLength == 0) return lines;

            long pos = fileLength - 1;
            java.io.ByteArrayOutputStream lineBuffer = new java.io.ByteArrayOutputStream();

            while (pos >= 0 && lines.size() < maxLines) {
                raf.seek(pos);
                int b = raf.read();
                if (b == '\n') {
                    if (lineBuffer.size() > 0) {
                        byte[] bytes = lineBuffer.toByteArray();
                        reverseByteArray(bytes);
                        lines.add(new String(bytes, StandardCharsets.UTF_8));
                        lineBuffer.reset();
                    }
                } else if (b != '\r') {
                    lineBuffer.write(b);
                }
                pos--;
            }

            if (lineBuffer.size() > 0 && lines.size() < maxLines) {
                byte[] bytes = lineBuffer.toByteArray();
                reverseByteArray(bytes);
                lines.add(new String(bytes, StandardCharsets.UTF_8));
            }
        }

        // Переворачиваем, чтобы строки шли в хронологическом порядке
        Collections.reverse(lines);
        return lines;
    }

    private static void reverseByteArray(byte[] array) {
        int i = 0;
        int j = array.length - 1;
        while (i < j) {
            byte tmp = array[i];
            array[i] = array[j];
            array[j] = tmp;
            i++;
            j--;
        }
    }
}
