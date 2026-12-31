package org.vaylorm.mattikagent.security;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.logging.Logger;
import java.util.UUID;

/**
 * Отвечает за автоматическое создание резервных копий конфигураций перед модификацией.
 */
public class BackupManager {

    private final File serverRoot;
    private final Path backupRoot;
    private final boolean enabled;
    private final Logger logger;
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    public BackupManager(File serverRoot, String backupFolder, boolean enabled, Logger logger) {
        if (serverRoot == null) {
            serverRoot = new File(".").getAbsoluteFile();
        }
        this.serverRoot = serverRoot.getAbsoluteFile();
        this.backupRoot = serverRoot.toPath().resolve(backupFolder).normalize();
        this.enabled = enabled;
        this.logger = logger;

        if (this.enabled) {
            try {
                Files.createDirectories(this.backupRoot);
            } catch (IOException e) {
                logger.warning("Не удалось создать директорию для бэкапов: " + e.getMessage());
            }
        }
    }

    public File createBackup(File targetFile) throws IOException {
        if (!enabled || targetFile == null || !targetFile.exists()) {
            return null;
        }

        Files.createDirectories(backupRoot);
        String timestamp = LocalDateTime.now().format(FORMATTER);
        String relKey = getSanitizedPathKey(targetFile);
        String backupName = timestamp + "_" + UUID.randomUUID() + "_" + relKey + ".bak";
        Path backupPath = backupRoot.resolve(backupName);

        Files.copy(targetFile.toPath(), backupPath);
        logger.info("[BackupManager] Создана резервная копия: " + backupPath.getFileName());
        return backupPath.toFile();
    }

    public File createDeleteBackup(File targetFile) throws IOException {
        if (!enabled || targetFile == null || !targetFile.exists()) {
            return null;
        }

        Path deletedFolder = backupRoot.resolve("deleted");
        Files.createDirectories(deletedFolder);
        String timestamp = LocalDateTime.now().format(FORMATTER);
        String relKey = getSanitizedPathKey(targetFile);
        String backupName = timestamp + "_" + UUID.randomUUID() + "_DELETED_" + relKey;
        Path backupPath = deletedFolder.resolve(backupName);

        Files.copy(targetFile.toPath(), backupPath);
        logger.info("[BackupManager] Создана резервная копия перед удалением: " + backupPath.getFileName());
        return backupPath.toFile();
    }

    /**
     * Находит самую свежую резервную копию для целевого файла.
     */
    public File findLatestBackup(File targetFile) {
        if (!enabled || targetFile == null || !Files.exists(backupRoot)) {
            return null;
        }
        String exactKeySuffix = "_" + getSanitizedPathKey(targetFile) + ".bak";
        String legacySuffix = "_" + targetFile.getName() + ".bak";

        try (var stream = Files.list(backupRoot)) {
            var allBackups = stream.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(Path::toFile).toList();

            // Сначала ищем точное совпадение по относительному пути (защита от коллизий config.yml)
            File exactMatch = allBackups.stream()
                     .filter(f -> f.getName().endsWith(exactKeySuffix)
                            && f.getName().substring(0, f.getName().length() - exactKeySuffix.length())
                            .matches("\\d{8}_\\d{6}_\\d{3}(?:_[0-9a-fA-F-]{36})?"))
                    .max((f1, f2) -> Long.compare(f1.lastModified(), f2.lastModified()))
                    .orElse(null);

            if (exactMatch != null) {
                return exactMatch;
            }

            // Fallback для старых бэкапов
            return allBackups.stream()
                     .filter(f -> f.getName().endsWith(legacySuffix)
                            && f.getName().substring(0, f.getName().length() - legacySuffix.length())
                            .matches("\\d{8}_\\d{6}(?:_\\d{3})?"))
                    .max((f1, f2) -> Long.compare(f1.lastModified(), f2.lastModified()))
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private String getSanitizedPathKey(File targetFile) {
        try {
            return serverRoot.toPath().relativize(targetFile.toPath()).toString().replaceAll("[^a-zA-Z0-9.-]", "_");
        } catch (Exception e) {
            return targetFile.getName();
        }
    }

    /**
     * Восстанавливает файл из самой последней резервной копии .bak.
     */
    public File restoreLatestBackup(File targetFile) throws IOException {
        File latest = findLatestBackup(targetFile);
        if (latest == null || !latest.exists()) {
            return null;
        }
        Path target = targetFile.getCanonicalFile().toPath();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".mattik-rollback-", ".tmp");
        try {
            Files.copy(latest.toPath(), temporary, StandardCopyOption.REPLACE_EXISTING);
            if (Files.exists(target) && Files.getFileAttributeView(target, java.nio.file.attribute.PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(target));
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        logger.info("[BackupManager] Файл '" + targetFile.getName() + "' успешно восстановлен из бэкапа: " + latest.getName());
        return latest;
    }
}
