package org.vaylorm.mattikagent.skills;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Менеджер динамических навыков (Skills) агента.
 * Хранит инструкции и рецепты в plugins/MattikAgent/skills/<name>/SKILL.md или <name>.md.
 */
public class SkillManager {

    private final File skillsDir;
    private static final Pattern DESC_PATTERN = Pattern.compile("(?im)^description:\\s*[\"']?(.*?)[\"']?\\s*$");

    public record SkillInfo(String name, String description, File file) {}

    public SkillManager(File serverRoot) {
        File root = serverRoot != null ? serverRoot.getAbsoluteFile() : new File(".").getAbsoluteFile();
        this.skillsDir = new File(root, "plugins/MattikAgent/skills");
        if (!skillsDir.exists()) {
            skillsDir.mkdirs();
        }
    }

    /**
     * Сканирует директорию skills и возвращает список доступных навыков с их краткими описаниями.
     */
    public List<SkillInfo> listSkills() {
        List<SkillInfo> list = new ArrayList<>();
        if (!skillsDir.exists() || !skillsDir.isDirectory()) {
            return list;
        }

        File[] files = skillsDir.listFiles();
        if (files == null) return list;

        for (File f : files) {
            if (f.isDirectory()) {
                File skillMd = new File(f, "SKILL.md");
                if (skillMd.exists()) {
                    list.add(new SkillInfo(f.getName(), extractDescription(skillMd), skillMd));
                }
            } else if (f.isFile() && f.getName().endsWith(".md")) {
                String name = f.getName().substring(0, f.getName().length() - 3);
                list.add(new SkillInfo(name, extractDescription(f), f));
            }
        }

        return list;
    }

    /**
     * Читает полное содержимое навыка.
     */
    public String loadSkillContent(String name) {
        File f1 = new File(skillsDir, name + "/SKILL.md");
        if (f1.exists()) {
            try { return Files.readString(f1.toPath(), StandardCharsets.UTF_8); } catch (Exception ignored) {}
        }
        File f2 = new File(skillsDir, name + ".md");
        if (f2.exists()) {
            try { return Files.readString(f2.toPath(), StandardCharsets.UTF_8); } catch (Exception ignored) {}
        }
        return null;
    }

    /**
     * Создаёт или обновляет навык в папке plugins/MattikAgent/skills/<name>/SKILL.md.
     */
    public boolean saveSkill(String name, String description, String content) {
        if (name == null || name.isBlank()) return false;
        String safeName = name.trim().toLowerCase().replaceAll("[^a-z0-9_-]", "_");
        if (safeName.isEmpty() || safeName.equals("_") || safeName.length() > 100) return false;

        File targetFolder = new File(skillsDir, safeName);
        if (!targetFolder.exists()) {
            targetFolder.mkdirs();
        }

        File skillFile = new File(targetFolder, "SKILL.md");
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("name: \"").append(safeName).append("\"\n");
        sb.append("description: \"").append(description != null ? description.replace("\"", "'") : "").append("\"\n");
        sb.append("---\n\n");
        sb.append(content != null ? content.trim() : "").append("\n");

        try {
            java.nio.file.Path target = skillFile.toPath();
            java.nio.file.Path parent = target.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            java.nio.file.Path tmp = Files.createTempFile(parent, ".skill-", ".tmp");
            try {
                Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Формирует блок <available_skills> для включения в системный промпт.
     */
    public String buildSkillsPromptSnippet() {
        List<SkillInfo> skills = listSkills();
        if (skills.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("=== ДОСТУПНЫЕ НАВЫКИ И РЕЦЕПТЫ АГЕНТА (SKILLS) ===\n");
        sb.append("Перед исследованием файлов проверь, нет ли подходящего навыка ниже. Если задача совпадает, вызови 'load_skill', чтобы мгновенно получить готовый канон и рецепт без лишних шагов чтения!\n");
        sb.append("<available_skills>\n");
        for (SkillInfo s : skills) {
            sb.append("  <skill>\n");
            sb.append("    <name>").append(s.name()).append("</name>\n");
            sb.append("    <description>").append(s.description()).append("</description>\n");
            sb.append("  </skill>\n");
        }
        sb.append("</available_skills>\n\n");

        return sb.toString();
    }

    private String extractDescription(File file) {
        try {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                Matcher m = DESC_PATTERN.matcher(line);
                if (m.find()) {
                    return m.group(1).trim();
                }
                if (line.startsWith("# ")) {
                    return line.substring(2).trim();
                }
            }
        } catch (Exception ignored) {}
        return "Пользовательский навык агента";
    }

    public File getSkillsDir() {
        return skillsDir;
    }
}
