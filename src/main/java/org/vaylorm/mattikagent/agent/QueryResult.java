package org.vaylorm.mattikagent.agent;

import java.util.List;

/**
 * Итоговый результат обработки запроса агентом со списком предпринятых шагов.
 */
public record QueryResult(String content, List<ActionStep> steps, long durationMs, long promptTokens, long completionTokens) {

    public QueryResult(String content, List<ActionStep> steps, long durationMs) {
        this(content, steps, durationMs, 0, 0);
    }

    public boolean hasSteps() {
        return steps != null && !steps.isEmpty();
    }

    public long totalTokens() {
        return promptTokens + completionTokens;
    }
}
