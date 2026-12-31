package org.vaylorm.mattikagent.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgentConfigTest {

    @Test
    void значенияПоУмолчаниюРазумны() {
        AgentConfig config = AgentConfig.fromMap(Map.of());

        assertTrue(config.isDiscordEnabled());
        assertTrue(config.isUseDiscordSrv());
        assertTrue(config.isAllowAllChannelMembers());
        assertFalse(config.isAllowPublicChannel());
        assertEquals("", config.getDiscordToken());

        assertEquals("http://127.0.0.1:8045/v1", config.getLlmBaseUrl());
        assertEquals("gemini-3.8-flash", config.getLlmModel());
        assertEquals(32768, config.getLlmMaxTokens());
        assertEquals(300, config.getLlmTimeoutSeconds());

        assertTrue(config.isTigerMode());
        assertEquals(20, config.getMaxHistoryMessages());
        assertEquals(0, config.getMaxIterations());
        assertEquals(0, config.getMaxTaskDurationMinutes());
        assertEquals(250000, config.getMaxToolArgumentChars());
        assertFalse(config.isDebugLogPayloads());

        assertTrue(config.isBackupBeforeEdit());
        assertEquals("backups/agent/", config.getBackupFolder());
        assertEquals(100, config.getMaxLogLines());
    }

    @Test
    void парситПереопределённыеЗначения() {
        AgentConfig config = AgentConfig.fromMap(Map.of(
                "discord", Map.of(
                        "enabled", false,
                        "use_discordsrv", false,
                        "allow_all_channel_members", false,
                        "channel_ids", java.util.List.of("111", "222")
                ),
                "llm", Map.of(
                        "model", "gpt-4o",
                        "max_tokens", 4096
                ),
                "agent", Map.of(
                        "mode", "economy",
                        "max_history_messages", 8
                ),
                "security", Map.of(
                        "max_iterations", 42,
                        "max_task_minutes", 15,
                        "debug_log_payloads", true
                ),
                "quotas", Map.of(
                        "enabled", false,
                        "window_hours", 3,
                        "default_limit_tokens", 500000
                )
        ));

        assertFalse(config.isDiscordEnabled());
        assertFalse(config.isUseDiscordSrv());
        assertFalse(config.isAllowAllChannelMembers());
        assertEquals(2, config.getChannelIds().size());
        assertEquals("gpt-4o", config.getLlmModel());
        assertEquals(4096, config.getLlmMaxTokens());
        assertFalse(config.isTigerMode());
        assertEquals(8, config.getMaxHistoryMessages());
        assertEquals(42, config.getMaxIterations());
        assertEquals(15, config.getMaxTaskDurationMinutes());
        assertTrue(config.isDebugLogPayloads());
        assertFalse(config.isQuotasEnabled());
        assertEquals(3, config.getQuotaWindowHours());
        assertEquals(500000L, config.getQuotaDefaultLimit());
    }

    @Test
    void квотыПоУмолчаниюВключеныВКлассе() {
        // AgentConfig сам по себе считает квоты включёнными; в config.yml они выключены явно.
        assertTrue(AgentConfig.fromMap(Map.of()).isQuotasEnabled());
    }

    @Test
    void парситПользовательскиеЛимитыКвот() {
        AgentConfig config = AgentConfig.fromMap(Map.of(
                "quotas", Map.of(
                        "custom_users", Map.of("123", -1),
                        "custom_roles", Map.of("Admin", 5000000)
                )
        ));
        assertEquals(-1L, config.getQuotaCustomUsers().get("123"));
        assertEquals(5000000L, config.getQuotaCustomRoles().get("Admin"));
    }

    @Test
    void тигрИИгнорПаузВEconomy() {
        AgentConfig tiger = AgentConfig.fromMap(Map.of("agent", Map.of("mode", "tiger"), "llm", Map.of("step_delay_ms", 1200)));
        assertTrue(tiger.isTigerMode());
        assertEquals(0, tiger.getEffectiveStepDelayMs());

        AgentConfig economy = AgentConfig.fromMap(Map.of("agent", Map.of("mode", "economy"), "llm", Map.of("step_delay_ms", 1200)));
        assertFalse(economy.isTigerMode());
        assertEquals(1200, economy.getEffectiveStepDelayMs());
    }
    @Test
    void publicWebToolsDefaultToExaButRespectExplicitDisable() {
        AgentConfig defaults = AgentConfig.fromMap(Map.of());
        assertTrue(defaults.isWebSearchEnabled());
        assertEquals("exa", defaults.getWebSearchProvider());
        AgentConfig disabled = AgentConfig.fromMap(Map.of("agent", Map.of("web_search", Map.of("enabled", false))));
        assertFalse(disabled.isWebSearchEnabled());
    }
}
