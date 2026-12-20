package org.vaylorm.mattikagent.agent;

/**
 * Описание одного шага вызова инструмента агентом.
 */
public record ActionStep(String toolName, String target, boolean success, String resultBrief) {

    public String toMarkdown() {
        String icon = success ? "✅" : "⚠️";
        StringBuilder sb = new StringBuilder();
        sb.append(icon).append(" `").append(toolName).append("`");
        if (target != null && !target.isBlank()) {
            sb.append(" → *").append(target).append("*");
        }
        if (resultBrief != null && !resultBrief.isBlank()) {
            sb.append(" (").append(resultBrief).append(")");
        }
        return sb.toString();
    }
}
