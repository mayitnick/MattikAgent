package org.vaylorm.mattikagent.tools;

import com.google.gson.JsonObject;

/**
 * Базовый интерфейс строго типизированного инструмента агента.
 */
public interface AgentTool {

    /**
     * Системное имя функции для вызова LLM.
     */
    String getName();

    /**
     * Понятное описание назначения инструмента для системного промпта LLM.
     */
    String getDescription();

    /**
     * JSON-схема входных параметров в формате JSON Schema (OpenAI compatible).
     */
    JsonObject getParametersSchema();

    /**
     * Выполнение инструмента с переданными аргументами.
     * Возвращает JSON-объект с результатом.
     */
    JsonObject execute(JsonObject args) throws Exception;
}
