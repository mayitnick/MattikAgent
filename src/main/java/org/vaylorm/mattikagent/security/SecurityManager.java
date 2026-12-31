package org.vaylorm.mattikagent.security;

import org.vaylorm.mattikagent.config.AgentConfig;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/**
 * Менеджер безопасности: защита файловой системы от Path Traversal,
 * белые списки файлов и RBAC авторизация.
 */
public class SecurityManager {

    private final File serverRoot;
    private volatile AgentConfig config;
    private volatile List<String> allowedDirectories;
    private volatile List<String> forbiddenFiles;

    public SecurityManager(File serverRoot, AgentConfig config) {
        if (serverRoot == null) {
            serverRoot = new File(".").getAbsoluteFile();
        }
        this.serverRoot = serverRoot.toPath().toAbsolutePath().normalize().toFile();
        this.config = config;
        this.allowedDirectories = config != null ? config.getAllowedDirectories() : List.of();
        this.forbiddenFiles = config != null ? config.getForbiddenFiles() : List.of();
    }

    public void updateConfig(AgentConfig newConfig) {
        this.config = newConfig;
        if (newConfig != null) {
            this.allowedDirectories = newConfig.getAllowedDirectories();
            this.forbiddenFiles = newConfig.getForbiddenFiles();
        }
    }

    SecurityManager(File serverRoot, List<String> allowedDirectories, List<String> forbiddenFiles) {
        this.serverRoot = serverRoot.toPath().toAbsolutePath().normalize().toFile();
        this.config = null;
        this.allowedDirectories = List.copyOf(allowedDirectories);
        this.forbiddenFiles = List.copyOf(forbiddenFiles);
    }

    /**
     * Проверяет и резолвит путь к файлу с защитой от выхода за пределы разрешенных директорий.
     */
    public File validateAndResolvePath(String relativePath) throws SecurityException {
        if (relativePath == null || relativePath.isBlank()) {
            throw new SecurityException("Указан пустой путь к файлу!");
        }

        // Предотвращаем прямое указание дисков или корня
        if (relativePath.startsWith("/") || relativePath.startsWith("\\") || relativePath.contains(":")) {
            throw new SecurityException("Абсолютные пути запрещены. Используйте относительный путь от корня сервера.");
        }

        Path resolved = serverRoot.toPath().resolve(relativePath).normalize();

        // Проверка: файл обязан быть внутри serverRoot
        if (!resolved.startsWith(serverRoot.toPath())) {
            throw new SecurityException("Попытка выхода за пределы корня сервера (Path Traversal обнаружен)!");
        }

        Path relativeResolved = serverRoot.toPath().relativize(resolved);
        // The engine owns session history and project-context storage. Generic tools,
        // recursive search, and mutation paths cannot read or alter cross-session state.
        if (relativeResolved.getNameCount() >= 3
                && relativeResolved.getName(0).toString().equalsIgnoreCase("plugins")
                && relativeResolved.getName(1).toString().equalsIgnoreCase("MattikAgent")) {
            String managed = relativeResolved.getName(2).toString().toLowerCase(java.util.Locale.ROOT);
            if (managed.equals("project-context") || managed.equals("sessions.json") || managed.startsWith(".sessions-")) {
                throw new SecurityException("Session/context storage is engine-managed and inaccessible to generic tools.");
            }
        }

        // Запрещённый каталог запрещает и все вложенные объекты.
        for (String forbidden : forbiddenFiles) {
            if (!forbidden.isBlank() && resolved.endsWith(forbidden)) {
                throw new SecurityException("Доступ к файлу '" + forbidden + "' строго запрещен политикой безопасности сервера!");
            }
            for (Path part : relativeResolved) {
                if (!forbidden.isBlank() && part.toString().equalsIgnoreCase(forbidden)) {
                    throw new SecurityException("Доступ к файлу '" + forbidden + "' строго запрещен политикой безопасности сервера!");
                }
            }
        }

        // Проверка разрешенных директорий и корневых файлов
        boolean allowed = resolved.equals(serverRoot.toPath());

        for (String allowedEntry : allowedDirectories) {
            Path allowedPath = serverRoot.toPath().resolve(allowedEntry).normalize();
            if (!allowedEntry.isBlank() && allowedPath.startsWith(serverRoot.toPath())
                    && (resolved.startsWith(allowedPath) || relativeResolved.toString().equalsIgnoreCase(allowedEntry))) {
                allowed = true;
                break;
            }
        }

        if (!allowed) {
            throw new SecurityException("Файл '" + relativePath + "' не входит в белый список разрешенных директорий (allowed_directories)!");
        }

        // Проверяем каждый существующий компонент, в том числе junction Windows.
        // Отсутствующие компоненты разрешены для последующего создания файла.
        try {
            Path realRoot = serverRoot.toPath().toRealPath();
            Path current = serverRoot.toPath();
            for (Path part : relativeResolved) {
                current = current.resolve(part);
                if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    Path expected = realRoot.resolve(serverRoot.toPath().relativize(current));
                    if (Files.isSymbolicLink(current) || !current.toRealPath().equals(expected)) {
                        throw new SecurityException("Символические ссылки и перенаправления в sandbox запрещены: " + relativePath);
                    }
                } else if (!Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new SecurityException("Не удалось проверить путь: " + relativePath);
                }
            }
        } catch (IOException e) {
            throw new SecurityException("Не удалось проверить реальный путь: " + relativePath, e);
        }
        return resolved.toFile();
    }

    /** SkillManager owns the skill store and history; generic writes cannot bypass revision/status checks. */
    public File validateAndResolveMutationPath(String relativePath) throws SecurityException {
        File file = validateAndResolvePath(relativePath);
        Path relative = serverRoot.toPath().relativize(file.toPath().toAbsolutePath().normalize());
        if (relative.getNameCount() >= 3
                && relative.getName(0).toString().equalsIgnoreCase("plugins")
                && relative.getName(1).toString().equalsIgnoreCase("MattikAgent")
                && relative.getName(2).toString().equalsIgnoreCase("skills")) {
            throw new SecurityException("Skill store is managed: use load_skill/save_skill (with expected_version), not generic file writes.");
        }
        return file;
    }
    /** Проверяет элемент рекурсивного обхода по той же политике, что и исходный путь. */
    public boolean isPathAllowed(File file) {
        try {
            Path absolute = file.toPath().toAbsolutePath().normalize();
            if (!absolute.startsWith(serverRoot.toPath()) || absolute.equals(serverRoot.toPath())) return false;
            validateAndResolvePath(serverRoot.toPath().relativize(absolute).toString());
            return true;
        } catch (SecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    /** Корень сервера не является каталогом белого списка для рекурсивных операций. */
    public boolean isServerRoot(File file) {
        return file != null && file.toPath().toAbsolutePath().normalize()
                .equals(serverRoot.toPath().toAbsolutePath().normalize());
    }

    /**
     * RBAC проверка прав пользователя Discord.
     */
    public boolean isUserAllowed(String userId, List<String> userRoles) {
        return DiscordAccessPolicy.isAllowed(config.isAllowAllChannelMembers(), userId, userRoles,
                config.getAllowedUsers(), config.getAllowedRoles());
    }
}
