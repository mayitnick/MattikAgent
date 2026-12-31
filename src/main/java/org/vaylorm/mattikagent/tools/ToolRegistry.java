package org.vaylorm.mattikagent.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonElement;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Comparator;
import org.vaylorm.mattikagent.llm.PromptCachePrefix;

/**
 * Реестр доступных инструментов агента и генератор JSON-схем Function Calling.
 */
public class ToolRegistry {

    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private static final Set<String> OPTIONAL = Set.of(
                "inspect_archive", "save_skill", "developer_feedback", "player_action",
                "web_search", "web_open", "web_fetch", "list_plugin_jars",
                "list_jar_classes", "inspect_jar_class", "send_discord_message",
                "discord_send_message", "discord_edit_message", "discord_delete_message",
                "discord_create_poll", "discord_add_reaction",
                "discord_read_channels", "discord_read_forum_threads", "discord_read_thread", "read_channel", "discord_read_admin_presence");
    public static boolean isKnownOptionalTool(String name) { return OPTIONAL.contains(name); }

    public void register(AgentTool tool) {
        tools.put(tool.getName(), tool);
    }

    public AgentTool get(String name) {
        return tools.get(name);
    }

    public Collection<AgentTool> getAll() {
        return Collections.unmodifiableCollection(tools.values());
    }

    /** Per-task Economy schema view: no registry mutation is shared between
     * unrelated administrators. A local discovery call exposes optional tools
     * on subsequent requests; it never grants permissions or executes them. */
    public ToolRegistry economyView() {
        return new EconomyRegistry(this);
    }

    /** Only explicit discovery state, suitable for a task-local checkpoint. */
    public Set<String> exposedOptionalTools() { return Set.of(); }

    /** Restore names, never definitions or permissions. Unknown/unregistered
     * names are ignored, including names removed since a server restart. */
    public void restoreOptionalTools(Collection<String> names) { }

    private static final class EconomyRegistry extends ToolRegistry {
        // Keep unknown extension tools and basic workflows advertised. Only
        // explicitly known, more specialized APIs are deferred.

        private final Set<String> deferred = new LinkedHashSet<>();
        private final Set<String> selected = new LinkedHashSet<>();

        EconomyRegistry(ToolRegistry source) {
            for (AgentTool tool : source.getAll().stream().sorted(Comparator.comparing(AgentTool::getName)).toList()) {
                register(tool);
                if (OPTIONAL.contains(tool.getName())) deferred.add(tool.getName());
            }
            // Do not shadow a real extension.
            if (!deferred.isEmpty() && get("discover_tools") == null)
                register(new DiscoveryTool());
            else if (get("discover_tools") != null) selected.addAll(deferred);
        }

        @Override public synchronized Set<String> exposedOptionalTools() {
            return Set.copyOf(selected);
        }

        @Override public synchronized void restoreOptionalTools(Collection<String> names) {
            if (names != null) for (String name : names)
                if (deferred.contains(name)) selected.add(name);
        }

        @Override public synchronized JsonArray getToolsSchemaJson() {
            JsonArray schemas = new JsonArray();
            JsonArray all = super.getToolsSchemaJson();
            // The core (including discovery) is an exact prefix in every Economy request.
            for (JsonElement item : all) {
                String name = item.getAsJsonObject().getAsJsonObject("function").get("name").getAsString();
                if (!deferred.contains(name)) schemas.add(item);
            }
            for (JsonElement item : all) {
                String name = item.getAsJsonObject().getAsJsonObject("function").get("name").getAsString();
                if (deferred.contains(name) && selected.contains(name)) schemas.add(item);
            }
            return schemas;
        }

        private class DiscoveryTool implements AgentTool {
            @Override public String getName() { return "discover_tools"; }

            @Override public String getDescription() {
                return "Expose full schemas of optional tools for the next model turn. "
                        + "Choose relevant exact names (not an execution). Available: "
                        + String.join(", ", deferred) + ".";
            }

            @Override public JsonObject getParametersSchema() {
                JsonObject item = new JsonObject();
                item.addProperty("type", "string");
                JsonArray names = new JsonArray();
                deferred.forEach(names::add);
                item.add("enum", names);
                JsonObject list = new JsonObject();
                list.addProperty("type", "array");
                list.addProperty("minItems", 1);
                list.addProperty("maxItems", 8);
                list.add("items", item);
                JsonObject properties = new JsonObject();
                properties.add("names", list);
                JsonArray required = new JsonArray();
                required.add("names");
                JsonObject schema = new JsonObject();
                schema.addProperty("type", "object");
                schema.addProperty("additionalProperties", false);
                schema.add("properties", properties);
                schema.add("required", required);
                return schema;
            }

            @Override public JsonObject execute(JsonObject args) {
                JsonObject out = new JsonObject();
                JsonElement names = args == null ? null : args.get("names");
                if (names == null || !names.isJsonArray()
                        || names.getAsJsonArray().isEmpty() || names.getAsJsonArray().size() > 8) {
                    out.addProperty("success", false);
                    out.addProperty("error", "Provide 1 to 8 optional tool names.");
                    return out;
                }
                Set<String> requested = new LinkedHashSet<>();
                for (JsonElement name : names.getAsJsonArray()) {
                    if (!name.isJsonPrimitive() || !name.getAsJsonPrimitive().isString()
                            || !deferred.contains(name.getAsString())) {
                        out.addProperty("success", false);
                        out.addProperty("error", "Unknown optional tool; use a name from the discovery catalog.");
                        return out;
                    }
                    requested.add(name.getAsString());
                }
                synchronized (EconomyRegistry.this) {
                    requested.removeAll(selected);
                    selected.addAll(requested);
                }
                JsonArray added = new JsonArray();
                requested.forEach(added::add);
                out.addProperty("success", true);
                out.add("newly_exposed", added);
                out.addProperty("message", added.isEmpty()
                        ? "These schemas are already exposed; use the relevant tool."
                        : "Full schemas will be visible on the next model turn.");
                return out;
            }
        }
    }

    /**
     * Формирует массив инструментов для передачи в OpenAI / Gemini Chat Completion API.
     */
    public JsonArray getToolsSchemaJson() {
        JsonArray array = new JsonArray();
        for (AgentTool tool : tools.values().stream().sorted(Comparator.comparing(AgentTool::getName)).toList()) {
            JsonObject item = new JsonObject();
            item.addProperty("type", "function");

            JsonObject fn = new JsonObject();
            fn.addProperty("name", tool.getName());
            fn.addProperty("description", tool.getDescription());
            fn.add("parameters", tool.getParametersSchema());

            item.add("function", fn);
            array.add(PromptCachePrefix.canonical(item));
        }
        return array;
    }
}
