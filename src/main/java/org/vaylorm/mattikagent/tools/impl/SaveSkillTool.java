package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.skills.SkillManager;
import org.vaylorm.mattikagent.tools.AgentTool;

/**
 * Инструмент сохранения нового навыка (Skill) в базу знаний агента.
 */
public class SaveSkillTool implements AgentTool {

    private final SkillManager skillManager;

    public SaveSkillTool(SkillManager skillManager) {
        this.skillManager = skillManager;
    }

    @Override
    public String getName() {
        return "save_skill";
    }

    @Override
    public String getDescription() {
        return "Создаёт или обновляет навык в папке plugins/MattikAgent/skills/. Используй ТОЛЬКО по просьбе администратора или после успешного решения сложной нетривиальной архитектурной задачи, чтобы не тратить шаги в будущем. Не создавай скиллы на простые разовые правки.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();

        JsonObject nameProp = new JsonObject();
        nameProp.addProperty("type", "string");
        nameProp.addProperty("description", "Уникальное системное имя скилла латиницей через дефис (например: 'custom-origins-race', 'executable-items-bows')");
        properties.add("name", nameProp);

        JsonObject descProp = new JsonObject();
        descProp.addProperty("type", "string");
        descProp.addProperty("description", "Краткое описание на 1 строку: когда использовать этот скилл и какую задачу он решает");
        properties.add("description", descProp);

        JsonObject contentProp = new JsonObject();
        contentProp.addProperty("type", "string");
        contentProp.addProperty("description", "Подробное руководство в формате Markdown: пошаговый алгоритм, канонический шаблон конфигурации, частые ошибки, команды перезагрузки и тестов");
        properties.add("content", contentProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("name");
        required.add("description");
        required.add("content");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();

        String name = "";
        for (String k : java.util.List.of("name", "skill_name", "skill", "id")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                name = args.get(k).getAsString().trim();
                break;
            }
        }
        String description = "";
        for (String k : java.util.List.of("description", "desc", "summary")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                description = args.get(k).getAsString().trim();
                break;
            }
        }
        String content = "";
        for (String k : java.util.List.of("content", "text", "guide", "recipe", "body")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                content = args.get(k).getAsString();
                break;
            }
        }

        if (name.isEmpty() || description.isEmpty() || content.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Параметры 'name', 'description' и 'content' обязательны.");
            return result;
        }

        boolean saved = skillManager.saveSkill(name, description, content);
        if (!saved) {
            result.addProperty("success", false);
            result.addProperty("error", "Не удалось сохранить файл скилла на диск.");
            return result;
        }

        result.addProperty("success", true);
        result.addProperty("name", name);
        result.addProperty("message", "Скилл '" + name + "' успешно сохранён! Теперь он появится в <available_skills> для будущих задач.");

        return result;
    }
}
