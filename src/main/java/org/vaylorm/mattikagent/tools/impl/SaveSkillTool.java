package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.vaylorm.mattikagent.skills.SkillManager;
import org.vaylorm.mattikagent.tools.AgentTool;

/** A proposed recipe is not a verified fact. */
public class SaveSkillTool implements AgentTool {
    private final SkillManager manager;
    public SaveSkillTool(SkillManager manager) { this.manager = manager; }
    @Override public String getName() { return "save_skill"; }
    @Override public String getDescription() {
        return "Сохраняет повторно используемый рецепт как DRAFT. Только после сложной решённой задачи или явной просьбы. Сначала load_skill для обновления; передай его version как expected_version. Не создавай дубли, не сохраняй секреты, личные данные или сырые логи. Проверенный статус присваивает человек, а не модель.";
    }
    @Override public JsonObject getParametersSchema() {
        JsonObject schema = new JsonObject(); schema.addProperty("type", "object");
        JsonObject p = new JsonObject();
        field(p, "name", "Stable skill ID (letters, digits, hyphens, underscores).");
        field(p, "description", "One short line: when to use this recipe.");
        field(p, "content", "Markdown recipe, context, prerequisites, validation, rollback; no duplicate YAML header.");
        field(p, "expected_version", "Exact version from load_skill for update; omit or use missing for create.");
        field(p, "applies_to", "Plugin names and known versions, or unknown. Do not invent versions.");
        field(p, "evidence", "Concise source or observed test result; distinguish observed from unverified. No raw secrets or logs.");
        schema.add("properties", p); JsonArray required = new JsonArray();
        for (String key : new String[]{"name", "description", "content"}) required.add(key);
        schema.add("required", required); return schema;
    }
    static void field(JsonObject p, String name, String description) {
        JsonObject prop = new JsonObject(); prop.addProperty("type", "string"); prop.addProperty("description", description); p.add(name, prop);
    }
    static String value(JsonObject a, String... names) {
        if (a == null) return "";
        for (String n : names) if (a.has(n) && a.get(n).isJsonPrimitive() && a.get(n).getAsJsonPrimitive().isString()) return a.get(n).getAsString();
        return "";
    }
    static JsonObject metadata(SkillManager.SkillInfo info) {
        JsonObject r = new JsonObject(); r.addProperty("name", info.name()); r.addProperty("description", info.description());
        r.addProperty("status", info.status().name()); r.addProperty("version", info.version());
        r.addProperty("applies_to", info.appliesTo()); r.addProperty("evidence", info.evidence());
        r.addProperty("verified_at", info.verifiedAt()); r.addProperty("verified_by", info.verifiedBy());
        r.addProperty("legacy_duplicate", info.legacyDuplicate()); return r;
    }
    @Override public JsonObject execute(JsonObject args) {
        String expected = value(args, "expected_version");
        SkillManager.SaveResult saved = manager.save(value(args,"name","skill_name","skill","id"),
                value(args,"description","desc","summary"), value(args,"content","text","guide","recipe","body"),
                expected.isBlank() ? null : expected, value(args,"applies_to"), value(args,"evidence"));
        JsonObject r = saved.info() == null ? new JsonObject() : metadata(saved.info());
        r.addProperty("success", saved.success());
        if (!saved.success()) r.addProperty("error", saved.error());
        else {
            r.addProperty("created", saved.created()); r.addProperty("unchanged", saved.unchanged());
            r.addProperty("write_committed", !saved.unchanged());
            r.addProperty("message", saved.unchanged() ? "Recipe already identical; no write." : "Recipe saved atomically as DRAFT, prior version retained. This is not a verified game mechanic.");
        }
        return r;
    }
}