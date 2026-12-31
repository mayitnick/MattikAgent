package org.vaylorm.mattikagent.agent;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Truthful, deterministic UI rendering. Tool acknowledgements are not proof of goal completion. */
public final class TaskPresentation {
    private TaskPresentation() {}

    public enum Receipt {
        VERIFIED("✓", "Проверка подтверждена"),
        WRITTEN("●", "Изменение записано"),
        RECEIVED("·", "Получен ответ"),
        UNVERIFIED("?", "Результат не проверен"),
        FAILED("!", "Ошибка / не выполнено");

        public final String icon;
        public final String label;
        Receipt(String icon, String label) { this.icon = icon; this.label = label; }
    }

    /** observations are generated from allowlisted structured fields by ActionStep. */
    public static Receipt receipt(ActionStep step) {
        if (step == null) return Receipt.FAILED;
        String fact = Objects.toString(step.observation(), "");
        String tool = Objects.toString(step.toolName(), "").toLowerCase(Locale.ROOT);
        if (fact.contains("Перезагрузка сообщила ошибку") || fact.contains("перезагрузка сообщила ошибку"))
            return Receipt.FAILED;
        if (fact.contains("неизвестен") || fact.contains("не проверен")) return Receipt.UNVERIFIED;
        if (fact.startsWith("Файл записан")) {
            if (fact.contains("плагин сообщил о перезагрузке")) return Receipt.VERIFIED;
            return Receipt.WRITTEN;
        }
        if (!step.success()) return Receipt.FAILED;
        if (fact.equals("Плагин сообщил о перезагрузке")
                || fact.equals("Контрольный вывод замечен")
                || fact.equals("Статическая проверка: OK")) return Receipt.VERIFIED;
        if (fact.equals("Найдены ошибки артефакта")) return Receipt.FAILED;
        if (fact.equals("Валидатор недоступен") || fact.contains("неизвестен")
                || fact.contains("не проверен") || fact.equals("Не запущено")) return Receipt.UNVERIFIED;
        return switch (tool) {
            case "read_config", "list_directory", "search_files", "grep_files",
                 "inspect_archive", "get_server_logs", "get_server_stats",
                 "load_skill", "find_skills", "search_docs", "open_docs",
                 "docs_search", "docs_open", "web_search", "web_open", "web_fetch",
                 "list_plugin_jars", "list_jar_classes", "inspect_jar_class" -> Receipt.RECEIVED;
            default -> Receipt.UNVERIFIED;
        };
    }

    public record Counts(int total, int verified, int written, int received, int unverified, int failed) {
        public String compact() {
            return total + " операций · проверок: " + verified + " · записей без проверки: " + written
                    + " · ответов: " + received + " · без проверки: " + unverified + " · ошибок: " + failed;
        }
    }

    public static Counts counts(List<ActionStep> steps) {
        int verified=0,written=0,received=0,unverified=0,failed=0;
        if (steps != null) for (ActionStep step:steps) {
            switch (receipt(step)) {
                case VERIFIED -> verified++;
                case WRITTEN -> written++;
                case RECEIVED -> received++;
                case UNVERIFIED -> unverified++;
                case FAILED -> failed++;
            }
        }
        return new Counts(verified+written+received+unverified+failed,verified,written,received,unverified,failed);
    }

    public static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException)
                && error.getCause() != null && error.getCause() != error) error=error.getCause();
        return error;
    }

    /** Exception messages can carry provider bodies/endpoints/secrets. Never echo them. */
    public static String errorReason(Throwable error, String reasonCode) {
        Throwable cause=unwrap(error);
        String kind=(Objects.toString(reasonCode,"")+" "+(cause == null ? "" : cause.getClass().getSimpleName())).toUpperCase(Locale.ROOT);
        if (kind.contains("CHECKPOINT_UNAVAILABLE")) return "Сохранённая задача недоступна для продолжения.";
        if (kind.contains("PROVIDER_UNAVAILABLE") || kind.contains("504") || kind.contains("503") || kind.contains("502"))
            return "Сервис модели временно недоступен.";
        if (kind.contains("TIMEOUT") || kind.contains("DEADLINE"))
            return "Истекло время ожидания ответа.";
        if (kind.contains("429") || kind.contains("RATE_LIMIT") || kind.contains("QUOTA"))
            return providerPauseMessage(kind);
        if (kind.contains("401") || kind.contains("403") || kind.contains("ACCESS_DENIED") || kind.contains("SECURITY"))
            return "Доступ отклонён. Проверьте права или настройку провайдера.";
        if (kind.contains("INVALIDPROVIDERRESPONSE"))
            return "Не получилось обработать ответ модели. Попробуй ещё раз.";
        if (kind.contains("PROVIDERSTATUSEXCEPTION"))
            return "Не получилось получить ответ модели. Попроси владельца проверить доступ.";
        if (kind.contains("CONTEXT") || kind.contains("TOKEN"))
            return "Достигнут предел контекста или токенов.";
        if (kind.contains("CANCELLATION") || kind.contains("INTERRUPTED"))
            return "Операция прервана.";
        return "Внутренняя ошибка агента.";
    }

    /** User-facing message based only on the provider's classified failure, not its raw body. */
    public static String providerPauseMessage(String reasonCode) {
        String kind=Objects.toString(reasonCode,"").toUpperCase(Locale.ROOT);
        if (kind.contains("QUOTA_EXHAUSTED") || kind.contains("HTTP_402"))
            return "Пока не могу продолжить: закончились доступные токены или баланс модели. Попроси владельца сервера проверить баланс и лимиты. Когда доступ восстановится, сможем продолжить.";
        if (kind.contains("HTTP_401") || kind.contains("HTTP_403") || kind.contains("ACCESS_DENIED") || kind.contains("AUTH"))
            return "Пока не могу продолжить: нет доступа к модели. Попроси владельца сервера проверить ключ и права доступа.";
        if (kind.contains("429") || kind.contains("RATE_LIMIT"))
            return "Сейчас модель не принимает новые запросы. Попробуй продолжить немного позже.";
        if (kind.contains("PROVIDER_UNAVAILABLE") || kind.contains("504") || kind.contains("503") || kind.contains("502") || kind.contains("TIMEOUT"))
            return "Сервис модели временно недоступен. Попробуй продолжить, когда он снова заработает.";
        return "Не получилось получить ответ модели. Попроси владельца сервера проверить доступ к модели.";
    }

    /** This means the change may be tried, not that anyone has tested gameplay. */
    public static String verificationNotice() {
        return "Изменения готовы к проверке в игре. Их работу в игре ещё не проверяли.";
    }

    public static String pauseReason(String reasonCode) {
        return switch (Objects.toString(reasonCode,"")) {
            case "soft_stop" -> "Пауза запрошена администратором.";
            case "budget_model_calls" -> "Достигнут заданный владельцем лимит обращений к модели.";
            case "budget_tokens" -> "Для этой задачи закончился запас токенов."; case "quota_budget" -> "Закончились доступные токены твоего лимита. Попроси владельца проверить выделенный лимит.";
            case "budget_time" -> "Достигнут заданный владельцем лимит времени.";
            case "budget_iterations" -> "Достигнут лимит итераций.";
            case "budget_tools" -> "Достигнут лимит вызовов инструментов.";
            case "loop_no_progress" -> "Обнаружена работа без новых результатов.";
            case "gameplay_load_unconfirmed" -> "Загрузка изменённой механики пока не подтверждена.";
            case "gameplay_feedback_unresolved" -> "Наблюдение получено, но результат исправления ещё не подтверждён.";
            case "checkpoint_storage" -> "Не удалось записать новую точку восстановления; доступна предыдущая безопасная точка.";
            case "artifact_validation_incomplete" -> "Проверка текущей версии файла не завершена.";
            case "unverified_completion", "completion_corrected_without_evidence" -> "Заявленный результат пока не подтверждён.";
            case "unresolved_mutations" -> "Исход части операций неизвестен. Повторять их вслепую нельзя.";
            case "model_reported_incomplete" -> "Модель сообщила, что задача не завершена.";
            case "limit_or_no_progress" -> "Цикл не смог безопасно продолжиться; состояние можно использовать для восстановления.";
            default -> "Выполнение приостановлено.";
        };
    }

    public static String errorText(Throwable error,String reasonCode,String id) {
        return errorReason(error,reasonCode) + "\nИдентификатор для диагностики: " + Objects.toString(id,"не назначен")
                + ". Подробности в журнале сервера; уже выполненные действия не откатываются автоматически.";
    }
}
