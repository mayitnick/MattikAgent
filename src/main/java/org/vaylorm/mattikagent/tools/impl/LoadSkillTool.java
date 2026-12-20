package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.skills.SkillManager;
import org.vaylorm.mattikagent.tools.AgentTool;

/**
 * Инструмент загрузки специализированного навыка (Skill) в контекст агента.
 */
public class LoadSkillTool implements AgentTool {

    private final SkillManager skillManager;

    public LoadSkillTool(SkillManager skillManager) {
        this.skillManager = skillManager;
    }

    @Override
    public String getName() {
        return "load_skill";
    }

    @Override
    public String getDescription() {
        return "Загружает подробную инструкцию и канонические шаблоны навыка из базы знаний plugins/MattikAgent/skills/. Вызывай, когда задача совпадает со скиллом из списка <available_skills>.";
    }

    @Override
    public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        JsonObject nameProp = new JsonObject();
        nameProp.addProperty("type", "string");
        nameProp.addProperty("description", "Имя скилла из списка доступных (например: 'create-origins-race', 'executable-items-weapons')");
        properties.add("name", nameProp);

        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("name");
        schema.add("required", required);

        return schema;
    }

    @Override
    public JsonObject execute(JsonObject args) throws Exception {
        JsonObject result = new JsonObject();
        String name = "";
        for (String k : java.util.List.of("name", "skill_name", "skill", "id")) {
            if (args.has(k) && !args.get(k).isJsonNull()) {
                name = args.get(k).getAsString().trim().toLowerCase();
                break;
            }
        }

        if (name.isEmpty()) {
            result.addProperty("success", false);
            result.addProperty("error", "Не указано имя скилла.");
            return result;
        }

        String content = skillManager.loadSkillContent(name);
        if (content == null || content.isBlank()) {
            result.addProperty("success", false);
            result.addProperty("error", "Скилл '" + name + "' не найден в папке skills.");
            return result;
        }

        result.addProperty("success", true);
        result.addProperty("name", name);
        result.addProperty("content", content);
        result.addProperty("message", "Навык '" + name + "' успешно загружен! Следуй его канонам и рецептам для решения задачи.");

        return result;
    }
}
