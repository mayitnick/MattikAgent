package org.vaylorm.mattikagent.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;

/**
 * Описание одного шага вызова инструмента агентом.
 */
public record ActionStep(String toolName, String target, boolean success, String resultBrief, String observation) {
    public ActionStep(String toolName, String target, boolean success, String resultBrief) {
        this(toolName, target, success, resultBrief, "");
    }

    /**
     * Safe factual progress for chat/UI. Only structured, allowlisted tool metadata;
     * never raw model thoughts, command arguments, output, or error payload text.
     */
    public static String observationFrom(String tool, JsonObject result, boolean success) {
        if (result == null) return "";
        if ("false".equals(value(result, "executed"))) return "Не запущено";
        boolean written = flag(result, "write_committed");
        boolean unknown = flag(result, "outcome_unknown") || flag(result, "reload_outcome_unknown");
        if (unknown) return written ? "Файл записан; результат команды неизвестен" : "Результат неизвестен";
        if (!success) {
            return switch (value(result, "error_code")) {
                case "SecurityException", "ACCESS_DENIED" -> "Доступ запрещён";
                case "PROGRESS_GUARD" -> "Повтор заблокирован";
                case "COMMAND_REJECTED", "COMMAND_NOT_EXECUTED", "STOPPED" -> "Не выполнено";
                default -> "Инструмент сообщил ошибку";
            };
        }
        if (java.util.Set.of("SENDER_REPORTED_ERROR","TARGET_REPORTED_ERROR").contains(value(result, "reload_observation_status")))
            return written ? "Файл записан; перезагрузка сообщила ошибку" : "Перезагрузка сообщила ошибку";
        if ("OBSERVATION_INCOMPLETE".equals(value(result, "reload_observation_status")))
            return written ? "Файл записан; вывод неполон, эффект не проверен" : "Команда отправлена; вывод неполон, эффект не проверен";
        if (flag(result, "reload_verified")) return written
                ? "Файл записан; плагин сообщил о перезагрузке" : "Плагин сообщил о перезагрузке";
        if (flag(result, "expected_output_observed")) return "Контрольный вывод замечен";
        if (written) {
            String count = count(result, "replacements_count");
            return count.isEmpty() ? "Файл записан" : "Файл записан, замен: " + count;
        }
        if ("DISPATCHED_UNVERIFIED".equals(value(result, "command_status"))
                || "DISPATCHED_UNVERIFIED".equals(value(result, "outcome"))) return "Команда отправлена; эффект не проверен";
        if ("read_config".equals(tool)) {
            String lines = count(result, "lines_read"), total = count(result, "total_lines");
            if (!lines.isEmpty() && !total.isEmpty()) return "Прочитано строк: " + lines + "/" + total;
        }
        String count = count(result, "total_matches");
        if (!count.isEmpty()) return "Совпадений: " + count + (flag(result, "truncated") ? " (частично)" : "");
        count = count(result, "total_found");
        if (!count.isEmpty()) return "Найдено: " + count + (flag(result, "truncated") ? " (частично)" : "");
        count = count(result, "total_files");
        if (!count.isEmpty()) return "Файлов: " + count;
        if ("validate_artifact".equals(tool)) {
            return switch (value(result, "validation_status")) {
                case "PASS" -> "\u0421\u0442\u0430\u0442\u0438\u0447\u0435\u0441\u043a\u0430\u044f \u043f\u0440\u043e\u0432\u0435\u0440\u043a\u0430: OK";
                case "FAIL" -> "\u041d\u0430\u0439\u0434\u0435\u043d\u044b \u043e\u0448\u0438\u0431\u043a\u0438 \u0430\u0440\u0442\u0435\u0444\u0430\u043a\u0442\u0430";
                default -> "\u0412\u0430\u043b\u0438\u0434\u0430\u0442\u043e\u0440 \u043d\u0435\u0434\u043e\u0441\u0442\u0443\u043f\u0435\u043d";
            };
        }
        if ("open_docs".equals(tool)) {
            if ("live_documentation".equals(value(result,"source_kind"))) return "Получена официальная документация";
            if ("catalog_fallback".equals(value(result,"source_kind"))) return "Справка из каталога, не свежая страница";
        }
        if ("search_docs".equals(tool) && result.has("matches") && result.get("matches").isJsonArray())
            return "Подходящих источников: " + Math.min(result.getAsJsonArray("matches").size(), 100);
        if ("web_search".equals(tool) && result.has("results") && result.get("results").isJsonArray())
            return "Веб-результатов: " + Math.min(result.getAsJsonArray("results").size(), 8);
        if (("web_open".equals(tool) || "web_fetch".equals(tool)) && "live_public_page".equals(value(result, "source_kind")))
            return "Получена веб-страница (внешний источник)";
        return "Инструмент сообщил успех";
    }

    private static String value(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }
    private static boolean flag(JsonObject o, String key) { return "true".equalsIgnoreCase(value(o,key)); }
    private static String count(JsonObject o, String key) {
        String v = value(o,key);
        return v.matches("[0-9]{1,7}") ? v : "";
    }


    public String toMarkdown() {
        String icon = success ? "✅" : "⚠️";
        StringBuilder sb = new StringBuilder();
        sb.append(icon).append(" `").append(toolName).append("`");
        if (target != null && !target.isBlank()) {
            sb.append(" → *").append(target).append("*");
        }
        if (resultBrief != null && !resultBrief.isBlank()) {
            sb.append(" (").append(resultBrief).append(")");
        }
        return sb.toString();
    }
}
