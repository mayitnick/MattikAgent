package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.skills.SkillManager;
import org.vaylorm.mattikagent.tools.AgentTool;

public class FindSkillsTool implements AgentTool {
    private final SkillManager manager;
    public FindSkillsTool(SkillManager manager) { this.manager = manager; }
    @Override public String getName() { return "find_skills"; }
    @Override public String getDescription() { return "Поиск существующих навыков по имени, описанию или версии/плагину, до 25 результатов. Используй перед созданием навыка или если нужного имени нет в каталоге."; }
    @Override public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject(); schema.addProperty("type", "object"); JsonObject p = new JsonObject();
        SaveSkillTool.field(p, "query", "Search terms, plugin or skill keyword."); schema.add("properties", p);
        JsonArray required = new JsonArray(); required.add("query"); schema.add("required", required); return schema;
    }
    @Override public JsonObject execute(JsonObject args) {
        JsonObject r = new JsonObject(); JsonArray matches = new JsonArray();
        String query = SaveSkillTool.value(args,"query");
        if (query.isBlank() || query.length() > 200) { r.addProperty("success", false); r.addProperty("error", "Query must be 1–200 chars."); return r; }
        for (SkillManager.SkillInfo s : manager.findSkills(query)) { JsonObject row = new JsonObject(); row.addProperty("name", s.name()); row.addProperty("status", s.status().name()); row.addProperty("description", s.description()); matches.add(row); }
        r.addProperty("success", true); r.add("matches", matches); return r;
    }
}