package org.vaylorm.mattikagent.agent;

import java.util.List;

/**
 * Слушатель прогресса ReAct-цикла для live-обновлений в Discord.
 */
@FunctionalInterface
public interface AgentProgressListener {

    /**
     * Вызывается при обновлении статуса или завершении шага инструмента.
     *
     * @param currentStatus Текстовое описание текущей фазы (например: 'Анализирую...', 'Выполняю list_directory...')
     * @param steps         Список шагов, выполненных на данный момент
     */
    void onProgress(String currentStatus, List<ActionStep> steps);
}
