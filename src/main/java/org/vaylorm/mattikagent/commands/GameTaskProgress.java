package org.vaylorm.mattikagent.commands;

import org.vaylorm.mattikagent.agent.ActionStep;
import org.vaylorm.mattikagent.agent.TaskPresentation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Presentation of actual tool receipts, never model reasoning or raw command/output. */
final class GameTaskProgress {
    private static final Set<String> FILE_TOOLS = Set.of("read_config", "write_config", "edit_file",
            "patch_yaml_config", "delete_file", "rollback_file", "list_directory", "search_files", "grep_files", "inspect_archive");
    private static final Pattern PATH = Pattern.compile("[\\p{L}\\p{N}_. /\\\\-]{1,200}");

    record StepView(String label, boolean success, TaskPresentation.Receipt receipt) {}
    record Snapshot(int total, int succeeded, List<StepView> recent, TaskPresentation.Counts evidence) {
        Snapshot { recent = List.copyOf(recent); }
        int failed() { return evidence.failed(); }
        String counts() { return total + " оп. · проверок: " + evidence.verified() + " · без проверки: " + evidence.unverified() + " · ошибок: " + evidence.failed(); }
        String last() {
            if (recent.isEmpty()) return "Нет результатов инструментов пока";
            var step = recent.getLast();
            return step.receipt().icon + " " + step.label();
        }
    }

    private GameTaskProgress() {}

    static Snapshot snapshot(List<ActionStep> steps) {
        if (steps == null || steps.isEmpty()) return new Snapshot(0, 0, List.of(), TaskPresentation.counts(List.of()));
        int succeeded = 0;
        List<StepView> recent = new ArrayList<>();
        int first = Math.max(0, steps.size() - 4);
        for (int i = 0; i < steps.size(); i++) {
            ActionStep step = steps.get(i);
            if (step == null) continue;
            if (step.success()) succeeded++;
            if (i >= first) recent.add(new StepView(label(step), step.success(), TaskPresentation.receipt(step)));
        }
        return new Snapshot(steps.size(), succeeded, recent, TaskPresentation.counts(steps));
    }

    static String label(ActionStep step) {
        String kind = step.toolName() == null ? "" : step.toolName().toLowerCase(Locale.ROOT);
        String action = switch (kind) {
            case "read_config" -> "Чтение файла";
            case "list_directory" -> "Просмотр каталога";
            case "grep_files", "search_files" -> "Поиск в файлах";
            case "inspect_archive" -> "Просмотр архива";
            case "write_config" -> "Запись файла";
            case "edit_file", "patch_yaml_config" -> "Правка файла";
            case "delete_file" -> "Удаление файла";
            case "rollback_file" -> "Восстановление файла";
            case "validate_artifact" -> "Проверка артефакта";
            case "get_server_logs" -> "Проверка журналов";
            case "get_server_stats" -> "Состояние сервера";
            case "execute_command", "player_action" -> "Серверная команда";
            case "plugin_control" -> "Управление плагином";
            case "find_skills", "load_skill" -> "Поиск готового опыта";
            case "save_skill" -> "Сохранение рецепта";
            case "list_plugin_jars" -> "Просмотр установленных JAR";
            case "list_jar_classes" -> "Поиск классов";
            case "inspect_jar_class" -> "Анализ сигнатур класса";
            case "docs_search", "search_docs" -> "Поиск документации";
            case "web_search" -> "Поиск в интернете";
            case "docs_open", "open_docs" -> "Чтение документации";
            case "web_open", "web_fetch" -> "Чтение веб-источника";
            default -> "Инструмент";
        };
        // Tool targets may contain raw console commands, search strings or secrets.
        // Never echo these. For filesystem tools, label only the bounded basename.
        if (FILE_TOOLS.contains(kind)) {
            String target = step.target();
            // The search tools may use a query/pattern as target when no file path was supplied.
            String safe = (Set.of("search_files", "grep_files").contains(kind) && target != null
                    && !target.contains("/") && !target.contains("\\") && !target.matches(".*\\.[a-zA-Z0-9]{1,8}")) ? "" : filename(target);
            if (!safe.isBlank()) action += " · " + safe;
        }
        String observed = step.observation();
        if (observed != null && !observed.isBlank()) action += " · " + shorten(observed, 65);
        return action;
    }

    static String filename(String target) {
        if (target == null || !PATH.matcher(target).matches()) return "";
        String normalized = target.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("..")) return "";
        String leaf = normalized.substring(normalized.lastIndexOf('/') + 1);
        return leaf.isBlank() || leaf.toLowerCase(Locale.ROOT).matches(".*(password|passwd|secret|token|credential|api.?key|authorization).*") ? "" : shorten(leaf, 36);
    }

    static String shorten(String text, int limit) {
        String safe = GameTaskText.clean(text).replaceAll("\\s+", " ").strip();
        int n = safe.codePointCount(0, safe.length());
        return n > limit ? safe.substring(0, safe.offsetByCodePoints(0, limit - 1)) + "…" : safe;
    }
}
