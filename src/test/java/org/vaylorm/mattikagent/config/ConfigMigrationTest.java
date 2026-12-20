package org.vaylorm.mattikagent.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConfigMigrationTest {
    @TempDir Path temp;

    @Test
    void addsMissingFieldsAndCommentsWithoutOverwritingExistingSettings() throws Exception {
        Path config = temp.resolve("config.yml");
        String old = """
                # Мой конфиг
                # Настраиваю Discord вручную
                discord:
                  enabled: false # временно отключено
                  channel_ids: ["mine"]
                  publish: {}
                llm:
                  api_key: "example-local-key"
                  system_prompt: |
                    Мой промпт.
                    # Эта строка — часть текста.
                unknown: null
                """;
        Files.writeString(config, old);
        String defaults = """
                discord:
                  enabled: true
                  channel_ids: [example]
                  # Настройки публикации
                  publish:
                    # Не включать автоматически
                    enabled: false
                    destination_channel_ids: [] # Список каналов
                llm:
                  api_key: new-default
                  # Время ожидания в секундах
                  timeout_seconds: 300
                  system_prompt: new-prompt
                agent:
                  # Часовой пояс дат
                  dialogue_timezone: UTC
                """;

        var migrated = ConfigMigration.apply(config, template(defaults));
        assertEquals(5, migrated.added());
        assertEquals(old, Files.readString(migrated.backup()));
        String updated = Files.readString(config);
        for (String token : List.of("# Мой конфиг", "# Настраиваю Discord вручную", "# временно отключено",
                "# Не включать автоматически", "# Список каналов", "# Время ожидания в секундах", "# Часовой пояс дат")) {
            assertTrue(updated.contains(token), token);
        }
        var values = parse(updated);
        var discord = (Map<?, ?>) values.get("discord");
        assertEquals(false, discord.get("enabled"));
        assertEquals(List.of("mine"), discord.get("channel_ids"));
        assertEquals(false, ((Map<?, ?>) discord.get("publish")).get("enabled"));
        assertEquals(List.of(), ((Map<?, ?>) discord.get("publish")).get("destination_channel_ids"));
        var llm = (Map<?, ?>) values.get("llm");
        assertEquals("example-local-key", llm.get("api_key"));
        assertEquals("Мой промпт.\n# Эта строка — часть текста.\n", llm.get("system_prompt"));
        assertEquals(300, llm.get("timeout_seconds"));
        assertTrue(values.containsKey("unknown"));
        assertNull(values.get("unknown"));

        var next = ConfigMigration.apply(config, template(defaults));
        assertEquals(0, next.added());
        assertNull(next.backup());
        assertEquals(updated, Files.readString(config));
        try (var files = Files.list(temp)) {
            assertEquals(2, files.count());
        }
    }

    @Test
    void bundledSchemaKeepsLegacyAccessAndDoesNotCopyExampleRoleQuotas() throws Exception {
        Path config = temp.resolve("config.yml");
        Files.writeString(config, """
                discord:
                  enabled: false
                  allow_public_channel: false
                quotas:
                  custom_roles:
                    MyOwnRole: 111
                """);

        try (var defaults = ConfigMigrationTest.class.getResourceAsStream("/config.yml")) {
            assertTrue(ConfigMigration.apply(config, defaults).added() > 0);
        }

        String result = Files.readString(config);
        var roles = ((Map<?, ?>) parse(result).get("quotas")).get("custom_roles");
        assertEquals(Map.of("MyOwnRole", 111), roles);
        var actual = AgentConfig.fromFile(config.toFile());
        var legacy = AgentConfig.fromMap(Map.of());
        assertFalse(actual.isDiscordEnabled());
        assertFalse(actual.isAllowPublicChannel());
        assertFalse(actual.isDiscordPublishEnabled());
        assertEquals(legacy.getChannelIds(), actual.getChannelIds());
        assertEquals(legacy.getAllowedRoles(), actual.getAllowedRoles());
        assertEquals(legacy.getAllowedDirectories(), actual.getAllowedDirectories());
        assertEquals(legacy.getForbiddenFiles(), actual.getForbiddenFiles());
        assertEquals(legacy.getMaxIterations(), actual.getMaxIterations());
        assertEquals(legacy.getLlmApiKey(), actual.getLlmApiKey());
        assertEquals(legacy.getLlmSystemPrompt(), actual.getLlmSystemPrompt());
        assertEquals(legacy.isQuotasEnabled(), actual.isQuotasEnabled());
        assertTrue(result.contains("# Только DiscordSRV."));
        assertTrue(result.contains("# Пусто = запрет всех публикаций"));
    }

    @Test
    void explicitNullAndWrongTypesAreNeverReplaced() throws Exception {
        Path config = temp.resolve("config.yml");
        Files.writeString(config, "discord: null\nllm: off\n");
        var result = ConfigMigration.apply(config, template("""
                discord:
                  enabled: true
                llm:
                  api_key: unset
                agent:
                  mode: tiger
                """));
        assertEquals(2, result.added());
        var parsed = parse(Files.readString(config));
        assertTrue(parsed.containsKey("discord"));
        assertNull(parsed.get("discord"));
        assertEquals(false, parsed.get("llm"));
    }

    @Test
    void malformedAmbiguousAndDuplicateYamlAreUnchanged() throws Exception {
        Path config = temp.resolve("config.yml");
        for (String original : List.of("discord: [\n", "- first\n- second\n",
                "discord: true\ndiscord: false\n", "a: &base {enabled: false}\ndiscord: *base\n")) {
            Files.writeString(config, original);
            assertThrows(IOException.class, () -> ConfigMigration.apply(config, template("new_key: 1\n")), original);
            assertEquals(original, Files.readString(config));
        }
        try (var files = Files.list(temp)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void alreadyCurrentConfigIsNotSavedOrBackedUp() throws Exception {
        Path config = temp.resolve("config.yml");
        String original = "# own comment\r\nllm: {model: 'keep-this'}\r\n";
        Files.writeString(config, original);
        var result = ConfigMigration.apply(config, template("llm:\n  model: default\n"));
        assertEquals(0, result.added());
        assertNull(result.backup());
        assertEquals(original, Files.readString(config));
    }

    @Test
    void retainsLineEndingStyleAndBomWhenAddingAKey() throws Exception {
        Path config = temp.resolve("config.yml");
        String original = "\uFEFF# header\r\nllm: {model: own}\r\n";
        Files.writeString(config, original);
        var result = ConfigMigration.apply(config, template("llm:\n  model: default\n  # Sample\n  timeout_seconds: 300\n"));
        assertEquals(1, result.added());
        String updated = Files.readString(config);
        assertTrue(updated.startsWith("\uFEFF"));
        assertFalse(updated.replace("\r\n", "").contains("\n"));
        assertTrue(updated.contains("# Sample"));
        assertEquals(original, Files.readString(result.backup()));
    }

    private static ByteArrayInputStream template(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<?, ?> parse(String yaml) {
        return new Yaml().load(yaml);
    }
}
