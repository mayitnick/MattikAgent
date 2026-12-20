package org.vaylorm.mattikagent.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Реестр доступных инструментов агента и генератор JSON-схем Function Calling.
 */
public class ToolRegistry {

    private final Map<String, AgentTool> tools = new LinkedHashMap<>();

    public void register(AgentTool tool) {
        tools.put(tool.getName(), tool);
    }

    public AgentTool get(String name) {
        return tools.get(name);
    }

    public Collection<AgentTool> getAll() {
        return Collections.unmodifiableCollection(tools.values());
    }

    /**
     * Формирует массив инструментов для передачи в OpenAI / Gemini Chat Completion API.
     */
    public JsonArray getToolsSchemaJson() {
        JsonArray array = new JsonArray();
        for (AgentTool tool : tools.values()) {
            JsonObject item = new JsonObject();
            item.addProperty("type", "function");

            JsonObject fn = new JsonObject();
            fn.addProperty("name", tool.getName());
            fn.addProperty("description", tool.getDescription());
            fn.add("parameters", tool.getParametersSchema());

            item.add("function", fn);
            array.add(item);
        }
        return array;
    }
}
