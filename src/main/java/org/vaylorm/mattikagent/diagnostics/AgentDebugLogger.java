package org.vaylorm.mattikagent.diagnostics;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.config.AgentConfig;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * Подробный JSONL-журнал работы агента с удалением известных секретов
 * и фоновой GZIP-архивацией (уровень BEST_COMPRESSION) в logs-archive/.
 */
public final class AgentDebugLogger implements AutoCloseable {

    private static final long DEFAULT_MAX_FILE_SIZE = 20L * 1024 * 1024;
    private static final int MAX_ARCHIVED_FILES = 100;
    private static final DateTimeFormatter ARCHIVE_TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").withZone(ZoneId.systemDefault());

    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)(Bearer\\s+)[^\\s,\\\"']+");
    private static final Pattern INLINE_SECRET_PATTERN = Pattern.compile(
            "(?i)(\\\"?(?:api[_-]?key|token|secret|password|authorization|client[_-]?secret)\\\"?\\s*[:=]\\s*\\\")[^\\\"]*(\\\")");
    private static final Pattern YAML_SECRET_PATTERN = Pattern.compile(
            "(?im)(\\b(?:api[_-]?key|token|secret|password|authorization|client[_-]?secret)\\b\\s*[:=]\\s*)[^\\s,;]+");
    private static final Pattern API_KEY_PATTERN = Pattern.compile("(?i)\\b(?:sk-[a-z0-9_-]{12,}|AIza[a-z0-9_-]{20,})\\b");

    private final File logFile;
    private final File archiveDir;
    private final long maxFileSize;
    private final Logger logger;
    private final Gson gson = new Gson();
    private final List<String> secrets = new ArrayList<>();
    private final ExecutorService archiveExecutor;
    private volatile DeveloperPanel developerPanel;
    private boolean unavailable;
    private boolean closed;

    public AgentDebugLogger(File serverRoot, AgentConfig config, Logger logger) {
        this(serverRoot, config, logger, DEFAULT_MAX_FILE_SIZE);
    }

    AgentDebugLogger(File serverRoot, AgentConfig config, Logger logger, long maxFileSize) {
        File root = serverRoot != null ? serverRoot.getAbsoluteFile() : new File(".").getAbsoluteFile();
        File baseDir = new File(root, "plugins/MattikAgent");
        this.logFile = new File(baseDir, "agent-debug.log");
        this.archiveDir = new File(baseDir, "logs-archive");
        this.maxFileSize = Math.max(1024L, maxFileSize);
        this.logger = logger;
        this.archiveExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "MattikAgent-LogArchiver");
            t.setDaemon(true);
            return t;
        });

        if (config != null) {
            addSecret(config.getLlmApiKey());
            addSecret(config.getDiscordToken());
        }
        try {
            File parent = logFile.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.createDirectories(archiveDir.toPath());
            archivePendingFilesAsync();
            rotateIfNeeded(0);
            event("logger.started", new JsonObject());
            logger.info("[MattikAgent] Подробная диагностика агента: " + logFile.getPath() + " (архив: " + archiveDir.getPath() + ")");
        } catch (Exception e) {
            unavailable = true;
            logger.warning("[MattikAgent] Не удалось открыть отдельный debug-журнал: " + e.getMessage());
        }
    }

    public synchronized void event(String type, JsonElement data) {
        if (closed) return;
        DeveloperPanel panel=developerPanel;
        if(panel!=null)try{panel.accept(type,data);}catch(RuntimeException ignored){}
        if(unavailable)return;
        try {
            JsonObject entry = new JsonObject();
            entry.addProperty("timestamp", Instant.now().toString());
            entry.addProperty("event", type);
            entry.add("data", data == null ? new JsonObject() : sanitize(data));
            String line = gson.toJson(entry) + System.lineSeparator();
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            rotateIfNeeded(bytes.length);
            Files.write(logFile.toPath(), bytes, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            unavailable = true;
            logger.warning("[MattikAgent] Debug-журнал отключен после ошибки записи: " + e.getMessage());
        }
    }

    public void event(String type, String key, String value) {
        JsonObject data = new JsonObject();
        data.addProperty(key, value);
        event(type, data);
    }

    public void setDeveloperPanel(DeveloperPanel panel){this.developerPanel=panel;}
    public boolean isDeveloperContextShapeEnabled(){
        DeveloperPanel panel=developerPanel;return panel!=null&&panel.contextShapeEnabled();
    }
    public void developerOnlyEvent(String type,JsonObject data){
        DeveloperPanel panel=developerPanel;if(panel!=null)try{panel.accept(type,data);}catch(RuntimeException ignored){}
    }

    public File getLogFile() {
        return logFile;
    }

    public File getArchiveDir() {
        return archiveDir;
    }

    private JsonElement sanitize(JsonElement value) {
        if (value == null || value.isJsonNull()) return value;
        if (value.isJsonObject()) {
            JsonObject sanitized = new JsonObject();
            for (var entry : value.getAsJsonObject().entrySet()) {
                if (isSensitiveKey(entry.getKey())) {
                    sanitized.addProperty(entry.getKey(), "[REDACTED]");
                } else {
                    sanitized.add(entry.getKey(), sanitize(entry.getValue()));
                }
            }
            return sanitized;
        }
        if (value.isJsonArray()) {
            com.google.gson.JsonArray sanitized = new com.google.gson.JsonArray();
            for (JsonElement item : value.getAsJsonArray()) sanitized.add(sanitize(item));
            return sanitized;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            return new com.google.gson.JsonPrimitive(sanitizeString(value.getAsString()));
        }
        return value.deepCopy();
    }

    private String sanitizeString(String value) {
        String sanitized = value;
        for (String secret : secrets) sanitized = sanitized.replace(secret, "[REDACTED]");
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = INLINE_SECRET_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]$2");
        sanitized = YAML_SECRET_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        return API_KEY_PATTERN.matcher(sanitized).replaceAll("[REDACTED]");
    }

    private boolean isSensitiveKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return normalized.contains("apikey") || normalized.equals("token") || normalized.endsWith("token")
                || normalized.contains("secret") || normalized.contains("password")
                || normalized.equals("authorization");
    }

    private void addSecret(String value) {
        if (value != null && !value.isBlank() && !"YOUR_API_KEY_HERE".equals(value)) secrets.add(value);
    }

    private void rotateIfNeeded(long incomingBytes) throws IOException {
        if (!logFile.exists() || logFile.length() + incomingBytes <= maxFileSize) return;

        File parent = logFile.getParentFile();
        String pendingName = "agent-debug-pending-" + System.currentTimeMillis() + "-" + System.nanoTime() + ".log";
        File pendingFile = new File(parent, pendingName);
        Files.move(logFile.toPath(), pendingFile.toPath(), StandardCopyOption.REPLACE_EXISTING);

        if (!archiveExecutor.isShutdown()) {
            archiveExecutor.submit(() -> compressPendingFile(pendingFile));
        } else {
            compressPendingFile(pendingFile);
        }
    }

    private void archivePendingFilesAsync() {
        File parent = logFile.getParentFile();
        if (parent == null || !parent.exists()) return;
        File[] pending = parent.listFiles((dir, name) -> name.startsWith("agent-debug-pending-") && name.endsWith(".log"));
        if (pending == null || pending.length == 0) return;
        Arrays.sort(pending, Comparator.comparingLong(File::lastModified));
        for (File f : pending) {
            if (!archiveExecutor.isShutdown()) {
                archiveExecutor.submit(() -> compressPendingFile(f));
            }
        }
    }

    private void compressPendingFile(File pendingFile) {
        if (pendingFile == null || !pendingFile.exists()) return;
        try {
            Files.createDirectories(archiveDir.toPath());
            String baseName = "agent-debug-" + ARCHIVE_TS_FORMAT.format(Instant.now());
            File targetGz = new File(archiveDir, baseName + ".log.gz");
            int suffix = 1;
            while (targetGz.exists()) {
                targetGz = new File(archiveDir, baseName + "_" + suffix++ + ".log.gz");
            }

            File tmpGz = new File(archiveDir, targetGz.getName() + ".tmp");
            byte[] buffer = new byte[16384];
            try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(pendingFile));
                 GZIPOutputStream gzos = new GZIPOutputStream(new BufferedOutputStream(new FileOutputStream(tmpGz))) {
                     {
                         def.setLevel(Deflater.BEST_COMPRESSION);
                     }
                 }) {
                int read;
                while ((read = bis.read(buffer)) != -1) {
                    gzos.write(buffer, 0, read);
                }
            }

            Files.move(tmpGz.toPath(), targetGz.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(pendingFile.toPath());
            pruneOldArchives();
        } catch (Exception e) {
            logger.warning("[MattikAgent] Не удалось заархивировать debug-лог " + pendingFile.getName() + ": " + e.getMessage());
        }
    }

    private void pruneOldArchives() {
        File[] archives = archiveDir.listFiles((dir, name) -> name.endsWith(".log.gz"));
        if (archives == null || archives.length <= MAX_ARCHIVED_FILES) return;
        Arrays.sort(archives, Comparator.comparingLong(File::lastModified));
        int toDelete = archives.length - MAX_ARCHIVED_FILES;
        for (int i = 0; i < toDelete; i++) {
            try {
                Files.deleteIfExists(archives[i].toPath());
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            event("logger.stopped", new JsonObject());
            closed = true;
            archiveExecutor.shutdown();
        }
        try {
            archiveExecutor.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
