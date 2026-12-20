package org.vaylorm.mattikagent.config;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Additive startup migration of the plugin's own YAML, preserving configured values and comments. */
public final class ConfigMigration {
    // These are user-owned collections, not a schema whose sample entries belong in existing servers.
    private static final Map<String, Object> LEGACY_DEFAULTS = Map.ofEntries(
            Map.entry("discord.channel_ids", List.of()),
            Map.entry("discord.allowed_roles", List.of()),
            Map.entry("security.allowed_directories", List.of()),
            Map.entry("security.forbidden_files", List.of()),
            Map.entry("llm.api_key", "sk-antigravity"),
            Map.entry("llm.system_prompt", "You are the server assistant for Mattik."),
            Map.entry("security.max_iterations", 500),
            Map.entry("agent.pruning.max_tool_chars", 8_000),
            Map.entry("quotas.enabled", true),
            Map.entry("quotas.custom_roles", Map.of()),
            Map.entry("quotas.custom_users", Map.of()));
    private static final int MAX_CONFIG_BYTES = 2 * 1024 * 1024;

    private ConfigMigration() {}

    public record Result(int added, Path backup) {}

    public static Result apply(Path target, InputStream template) throws IOException {
        if (template == null || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing template or regular config file");
        }
        if (Files.size(target) > MAX_CONFIG_BYTES) throw new IOException("Config is too large");
        String original = Files.readString(target, StandardCharsets.UTF_8);
        byte[] defaults = template.readNBytes(MAX_CONFIG_BYTES + 1);
        if (defaults.length > MAX_CONFIG_BYTES) throw new IOException("Template is too large");

        Yaml yaml = yaml();
        String updated;
        int count;
        try {
            var templateText = new String(defaults, StandardCharsets.UTF_8);
            Map<?, ?> before = asMap(yaml.load(original));
            // Safe load also rejects duplicated keys before the comment-preserving AST is edited.
            asMap(yaml.load(templateText));
            MappingNode tree = mapping(yaml.compose(new StringReader(original)));
            MappingNode schema = mapping(yaml.compose(new StringReader(templateText)));
            validateNodes(tree);
            validateNodes(schema);
            count = addMissing(tree, schema, "", yaml);
            if (count == 0) return new Result(0, null);

            StringWriter writer = new StringWriter();
            yaml.serialize(tree, writer);
            updated = writer.toString();
            if (!preserves(before, asMap(yaml.load(updated)))) {
                throw new IOException("Migration would alter existing values");
            }
        } catch (YAMLException e) {
            // YAML errors may quote a line containing credentials; don't relay raw details to logs.
            throw new IOException("Invalid YAML");
        }

        if (original.contains("\r\n")) updated = updated.replace("\n", "\r\n");
        if (original.startsWith("\uFEFF")) updated = "\uFEFF" + updated;
        Path dir = target.toAbsolutePath().getParent();
        Path staged = Files.createTempFile(dir, ".config-migration-", ".tmp");
        try {
            if (Files.getFileAttributeView(target, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS));
            }
            Files.writeString(staged, updated, StandardCharsets.UTF_8);
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                    || !Files.readString(target, StandardCharsets.UTF_8).equals(original)) {
                throw new IOException("Config changed during migration");
            }
            Path backup = Files.createTempFile(dir, "config.yml.before-migration-", ".bak");
            Files.writeString(backup, original, StandardCharsets.UTF_8);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return new Result(count, backup);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static Yaml yaml() {
        var loader = new LoaderOptions();
        loader.setAllowDuplicateKeys(false);
        loader.setProcessComments(true);
        var dumper = new DumperOptions();
        dumper.setProcessComments(true);
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumper.setSplitLines(false);
        return new Yaml(new SafeConstructor(loader), new Representer(dumper), dumper, loader);
    }

    private static MappingNode mapping(Node node) throws IOException {
        if (node instanceof MappingNode map && Tag.MAP.equals(node.getTag())) return map;
        throw new IOException("Config must be a YAML mapping");
    }

    private static Map<?, ?> asMap(Object value) throws IOException {
        if (value instanceof Map<?, ?> map) return map;
        throw new IOException("Config must be a YAML mapping");
    }

    private static void validateNodes(Node node) throws IOException {
        // An alias can share a mutable mapping between sections. Leave such files untouched.
        if (node.getAnchor() != null || Tag.MERGE.equals(node.getTag())) {
            throw new IOException("Config uses YAML aliases or merge keys");
        }
        if (node instanceof MappingNode m) {
            for (NodeTuple pair : m.getValue()) {
                validateNodes(pair.getKeyNode());
                validateNodes(pair.getValueNode());
            }
        } else if (node instanceof SequenceNode s) {
            for (Node item : s.getValue()) validateNodes(item);
        }
    }

    private static int addMissing(MappingNode target, MappingNode defaults, String parent, Yaml yaml) {
        Map<String, Node> existing = new HashMap<>();
        for (NodeTuple pair : target.getValue()) {
            if (pair.getKeyNode() instanceof ScalarNode key && Tag.STR.equals(key.getTag())) {
                existing.put(key.getValue(), pair.getValueNode());
            }
        }
        List<NodeTuple> additions = new ArrayList<>();
        int count = 0;
        for (NodeTuple pair : defaults.getValue()) {
            if (!(pair.getKeyNode() instanceof ScalarNode key) || !Tag.STR.equals(key.getTag())) continue;
            String name = key.getValue();
            String path = parent.isEmpty() ? name : parent + "." + name;
            Node fresh = pair.getValueNode();
            Node live = existing.get(name);
            if (live != null) {
                if (!LEGACY_DEFAULTS.containsKey(path) && live instanceof MappingNode liveMap
                        && fresh instanceof MappingNode schema) {
                    count += addMissing(liveMap, schema, path, yaml);
                }
                continue;
            }

            Node value = fresh;
            if (LEGACY_DEFAULTS.containsKey(path)) {
                Object fallback = LEGACY_DEFAULTS.get(path);
                value = yaml.represent(fallback);
                copyComments(fresh, value);
                if (path.equals("quotas.custom_users") || path.equals("quotas.custom_roles")) {
                    // Keep the field description, not sample entries or dangling block comments.
                    value.setEndComments(null);
                }
            } else if (fresh instanceof MappingNode schema) {
                var map = new MappingNode(Tag.MAP, new ArrayList<>(), schema.getFlowStyle());
                copyComments(schema, map);
                count += addMissing(map, schema, path, yaml);
                value = map;
            }
            additions.add(new NodeTuple(key, value));
        }
        if (!additions.isEmpty()) {
            target.setFlowStyle(DumperOptions.FlowStyle.BLOCK);
            target.getValue().addAll(additions);
        }
        return count + additions.size();
    }

    private static void copyComments(Node from, Node to) {
        to.setBlockComments(from.getBlockComments());
        to.setInLineComments(from.getInLineComments());
        to.setEndComments(from.getEndComments());
    }

    private static boolean preserves(Map<?, ?> before, Map<?, ?> after) {
        for (var entry : before.entrySet()) {
            Object key = entry.getKey();
            if (!after.containsKey(key)) return false;
            Object old = entry.getValue();
            Object value = after.get(key);
            if (old instanceof Map<?, ?> oldMap && value instanceof Map<?, ?> newMap) {
                if (!preserves(oldMap, newMap)) return false;
            } else if (!java.util.Objects.equals(old, value)) {
                return false;
            }
        }
        return true;
    }
}
