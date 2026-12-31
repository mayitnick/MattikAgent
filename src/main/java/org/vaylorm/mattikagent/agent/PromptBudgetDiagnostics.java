package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/** Numeric-only accounting of the first provider payload, before any tool results.
 * These are exact lengths and approximate section token weights, never a provider
 * tokenization or a copy of user prompts, files, schemas, keys or instructions. */
final class PromptBudgetDiagnostics {
    private static final Gson JSON = new Gson();
    private PromptBudgetDiagnostics() { }

    /** Caller passes the transmitted system message and the assembled historical
     * and current-goal parts (each once, before appending recall to the goal). */
    static JsonObject measure(String system, List<JsonObject> history, String currentGoal,
                              String projectRecall, String externalRecall, JsonArray toolSchemas) {
        JsonObject sections = new JsonObject();
        String prompt = system == null ? "" : system;
        String boundary="\n\n=== DYNAMIC SERVER CONTEXT ===\n";
        int boundaryIndex=prompt.lastIndexOf(boundary);
        String dynamic=boundaryIndex>=0?prompt.substring(boundaryIndex):"";
        if(boundaryIndex>=0)prompt=prompt.substring(0,boundaryIndex);
        String skillsSource=boundaryIndex>=0?dynamic:prompt;
        int skillsStart=skillsSource.indexOf("<available_skills>");
        int skillsEnd=skillsSource.indexOf("</available_skills>",Math.max(0,skillsStart));
        String skills="";
        if(skillsStart>=0&&skillsEnd>skillsStart){
            skillsEnd+="</available_skills>".length();
            skills=skillsSource.substring(skillsStart,skillsEnd);
            String remainder=skillsSource.substring(0,skillsStart)+skillsSource.substring(skillsEnd);
            if(boundaryIndex>=0)dynamic=remainder;else prompt=remainder;
        }
        // Operator policy belongs to the stable prefix; dynamic data is counted separately.
        String marker=" (plugins/MattikAgent/instructions.md) ===";
        int instructions=prompt.lastIndexOf(marker);
        String admin="";
        if(instructions>=0){
            int lineStart=prompt.lastIndexOf('\n',instructions);
            lineStart=lineStart<0?0:lineStart+1;
            admin=prompt.substring(lineStart);prompt=prompt.substring(0,lineStart);
        }
        add(sections,"system_policy",prompt);
        add(sections,"skill_index",skills);
        add(sections,"operator_instructions",admin);
        add(sections,"server_context",dynamic);
        sections.addProperty("stable_prefix_chars",boundaryIndex>=0?boundaryIndex:0);
        JsonArray hist = new JsonArray();
        if (history != null) history.forEach(hist::add);
        add(sections, "history_json", JSON.toJson(hist));
        add(sections, "current_goal", currentGoal);
        add(sections, "project_recall", projectRecall);
        add(sections, "external_recall", externalRecall);
        add(sections, "tool_schema_json", toolSchemas == null ? "[]" : JSON.toJson(toolSchemas));
        sections.addProperty("history_messages", hist.size());
        sections.addProperty("tool_count", toolSchemas == null ? 0 : toolSchemas.size());
        return sections;
    }

    private static void add(JsonObject out, String key, String raw) {
        String value = raw == null ? "" : raw;
        long quarters = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            quarters += c > 127 ? (Character.isSurrogate(c) ? 4 : 3)
                    : Character.isLetterOrDigit(c) || Character.isWhitespace(c) ? 1 : 2;
        }
        out.addProperty(key + "_chars", value.length());
        out.addProperty(key + "_estimated_tokens", (quarters + 3) / 4);
    }
}
