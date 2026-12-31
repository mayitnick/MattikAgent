package org.vaylorm.mattikagent.config;

import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.time.ZoneId;
import java.util.*;

/**
 * Типобезопасная конфигурация MattikAgent.
 * Полностью независима от Bukkit: использует SnakeYAML для парсинга config.yml.
 */
public class AgentConfig {

    private final boolean discordEnabled;
    private final boolean useDiscordSrv;
    private final boolean linkedAdminEnabled;
    private final boolean privateAgentChatEnabled;
    private final boolean allowAllChannelMembers;
    private final boolean allowPublicChannel;
    private final String discordToken;
    private final boolean discordPublishEnabled;
    private final List<String> discordPublishDestinations;
    private final List<String> channelIds;
    private final List<String> allowedRoles;
    private final List<String> allowedUsers;

    private volatile String llmBaseUrl;
    private volatile String llmApiKey;
    private volatile String llmModel;
    private final double llmTemperature;
    private final int llmMaxTokens;
    private final boolean autoModelLimits;
    private final boolean webSearchEnabled;
    private final String webSearchProvider;
    private final boolean jarInspectionEnabled;
    private final int llmTimeoutSeconds;
    private final int llmStepDelayMs;
    private final String llmSystemPrompt;

    private final List<String> allowedDirectories;
    private final List<String> forbiddenFiles;
    private final boolean backupBeforeEdit;
    private final String backupFolder;
    private final int maxLogLines;
    private final int maxIterations;
    private final int maxHistoryMessages;
    private final ZoneId dialogueZone;
    private final boolean developerFeedbackEnabled;
    private final boolean documentationEnabled;
    private final boolean documentationNetworkAllowed;
    private final List<String> documentationSources;
    private final int compactThreshold;
    private final boolean autoCompactEnabled;

    // Общий дедлайн задачи и лимит размера входных аргументов инструментов
    private final int maxTaskDurationMinutes;
    private final int maxToolArgumentChars;
    private final boolean debugLogPayloads;
    private final int reactMaxParallelTasks;
    private final int reactMaxToolCalls;
    private final int reactMaxModelCalls;
    private final long reactMaxTaskTokens;
    private final boolean reactRetryTransientErrors;
    private final boolean serverMapEnabled;
    private final boolean serverMapOwnerEnabled;
    private final int serverMapMaxEntries;
    private final int serverMapMaxChars;

    // Режим: "tiger" или "economy"
    private volatile boolean tigerMode;

    // Выборочное сжатие контекста (Selective Pruning) для режима economy
    private final int pruningKeepRecentTools;
    private final boolean pruningRetainReadConfigs;
    private final int pruningMaxToolChars;

    // Квоты токенов
    private final boolean quotasEnabled;
    private final int quotaWindowHours;
    private final long quotaDefaultLimit;
    private final Map<String, Long> quotaCustomUsers;
    private final Map<String, Long> quotaCustomRoles;

    private static int nonnegativeBudget(int value, int fallback) { return value < 0 ? fallback : value; }
    private static long nonnegativeBudget(long value, long fallback) { return value < 0 ? fallback : value; }

    public static AgentConfig fromFile(File file) {
        if (file == null || !file.exists()) {
            return fromMap(Map.of());
        }
        try (InputStream is = new FileInputStream(file)) {
            Yaml yaml = new Yaml();
            Map<String, Object> data = yaml.load(is);
            return fromMap(data != null ? data : Map.of());
        } catch (Exception e) {
            return fromMap(Map.of());
        }
    }

    public static AgentConfig fromMap(Map<String, Object> root) {
        return new AgentConfig(root);
    }

    @SuppressWarnings("unchecked")
    public AgentConfig(Map<String, Object> data) {
        Map<String, Object> discord = getSection(data, "discord");
        this.discordEnabled = getBool(discord, "enabled", true);
        this.useDiscordSrv = getBool(discord, "use_discordsrv", true);
        this.linkedAdminEnabled = getBool(getSection(discord, "linked_admin"), "enabled", false);
        this.privateAgentChatEnabled = getBool(getSection(data, "agent"), "private_chat_enabled", false);
        this.allowAllChannelMembers = getBool(discord, "allow_all_channel_members", true);
        this.allowPublicChannel = getBool(discord, "allow_public_channel", false);
        this.discordToken = getString(discord, "token", "");
        this.channelIds = getStringList(discord, "channel_ids");
        this.allowedRoles = getStringList(discord, "allowed_roles");
        this.allowedUsers = getStringList(discord, "allowed_users");
        Map<String, Object> publish = getSection(discord, "publish");
        this.discordPublishEnabled = getBool(publish, "enabled", false);
        this.discordPublishDestinations = List.copyOf(getStringList(publish, "destination_channel_ids"));

        Map<String, Object> llm = getSection(data, "llm");
        this.llmBaseUrl = getString(llm, "base_url", "http://127.0.0.1:8045/v1");
        this.llmApiKey = getString(llm, "api_key", "sk-antigravity");
        this.llmModel = getString(llm, "model", "gemini-3.8-flash");
        this.llmTemperature = getDouble(llm, "temperature", 0.45);
        this.llmMaxTokens = Math.max(1, getInt(llm, "max_tokens", 32768));
        this.autoModelLimits = getBool(llm, "auto_model_limits", true);
        this.llmTimeoutSeconds = getInt(llm, "timeout_seconds", 300);
        this.llmStepDelayMs = getInt(llm, "step_delay_ms", 1200);
        this.llmSystemPrompt = getString(llm, "system_prompt", "You are the server assistant for Mattik.");

        Map<String, Object> sec = getSection(data, "security");
        this.allowedDirectories = getStringList(sec, "allowed_directories");
        this.forbiddenFiles = getStringList(sec, "forbidden_files");
        this.backupBeforeEdit = getBool(sec, "backup_before_edit", true);
        this.backupFolder = getString(sec, "backup_folder", "backups/agent/");
        this.maxLogLines = getInt(sec, "max_log_lines", 100);
        this.maxIterations = nonnegativeBudget(getInt(sec, "max_iterations", 0), 500);
        this.maxTaskDurationMinutes = nonnegativeBudget(getInt(sec, "max_task_minutes", 0), 60);
        this.maxToolArgumentChars = Math.max(1000, getInt(sec, "max_tool_argument_chars", 250000));
        this.debugLogPayloads = getBool(sec, "debug_log_payloads", false);

        Map<String, Object> agent = getSection(data, "agent");
        Map<String,Object> serverMap=getSection(agent,"server_map");
        this.serverMapEnabled=getBool(serverMap,"enabled",true);
        this.serverMapOwnerEnabled=getBool(serverMap,"include_owner_paths",true);
        this.serverMapMaxEntries=Math.clamp(getInt(serverMap,"max_entries",8),1,12);
        this.serverMapMaxChars=Math.clamp(getInt(serverMap,"max_chars",550),100,700);
        this.maxHistoryMessages = getInt(agent, "max_history_messages", 20);
        Map<String,Object> webSearch = getSection(agent, "web_search");
        this.webSearchEnabled = getBool(webSearch, "enabled", true);
        this.webSearchProvider = getString(webSearch, "provider", "exa").trim().toLowerCase(Locale.ROOT);
        this.jarInspectionEnabled = getBool(getSection(agent, "jar_inspection"), "enabled", true);
        Map<String, Object> react = getSection(agent, "react");
        this.reactMaxParallelTasks = Math.max(1, Math.min(16, getInt(react, "max_parallel_tasks", 4)));
        this.reactMaxToolCalls = nonnegativeBudget(getInt(react, "max_tool_calls", 0), 256);
        this.reactMaxModelCalls = nonnegativeBudget(getInt(react, "max_model_calls", 0), 128);
        this.reactMaxTaskTokens = nonnegativeBudget(getLong(react, "max_task_tokens", 0L), 5_000_000L);
        this.reactRetryTransientErrors = getBool(react, "retry_transient_errors", true);
        this.developerFeedbackEnabled = getBool(getSection(agent, "developer_feedback"), "enabled", false);
        Map<String, Object> documentation = getSection(agent, "documentation");
        this.documentationEnabled = getBool(documentation, "enabled", true);
        this.documentationNetworkAllowed = getBool(documentation, "allow_network", true);
        this.documentationSources = List.copyOf(getStringList(documentation, "sources").isEmpty() && !documentation.containsKey("sources")
                ? List.of("*") : getStringList(documentation, "sources"));
        String zone = getString(agent, "dialogue_timezone", "UTC").trim();
        if (!ZoneId.getAvailableZoneIds().contains(zone) && !zone.equals("UTC")) {
            java.util.logging.Logger.getLogger(AgentConfig.class.getName())
                    .warning("Invalid agent.dialogue_timezone; falling back to UTC.");
            zone = "UTC";
        }
        this.dialogueZone = ZoneId.of(zone);
        this.compactThreshold = getInt(agent, "compact_threshold", 16);
        this.autoCompactEnabled = getBool(agent, "auto_compact", true);

        String rawMode = getString(agent, "mode", "tiger");
        this.tigerMode = rawMode.equalsIgnoreCase("tiger");

        Map<String, Object> pruning = getSection(agent, "pruning");
        this.pruningKeepRecentTools = Math.max(1, getInt(pruning, "keep_recent_tools", 2));
        this.pruningRetainReadConfigs = getBool(pruning, "retain_read_configs", true);
        this.pruningMaxToolChars = Math.max(2000, getInt(pruning, "max_tool_chars", 8000));

        Map<String, Object> quotas = getSection(data, "quotas");
        this.quotasEnabled = getBool(quotas, "enabled", true);
        this.quotaWindowHours = getInt(quotas, "window_hours", 5);
        this.quotaDefaultLimit = getLong(quotas, "default_limit_tokens", 2_000_000L);

        Map<String, Long> customUsers = new HashMap<>();
        Map<String, Object> usersSec = getSection(quotas, "custom_users");
        for (Map.Entry<String, Object> e : usersSec.entrySet()) {
            if (e.getValue() instanceof Number n) customUsers.put(e.getKey(), n.longValue());
        }
        this.quotaCustomUsers = Collections.unmodifiableMap(customUsers);

        Map<String, Long> customRoles = new HashMap<>();
        Map<String, Object> rolesSec = getSection(quotas, "custom_roles");
        for (Map.Entry<String, Object> e : rolesSec.entrySet()) {
            if (e.getValue() instanceof Number n) customRoles.put(e.getKey(), n.longValue());
        }
        this.quotaCustomRoles = Collections.unmodifiableMap(customRoles);
    }

    public boolean isDiscordEnabled() { return discordEnabled; }
    public boolean isUseDiscordSrv() { return useDiscordSrv; }
    public boolean isLinkedAdminEnabled() { return linkedAdminEnabled; }
    public boolean isPrivateAgentChatEnabled() { return privateAgentChatEnabled; }
    public boolean isAllowAllChannelMembers() { return allowAllChannelMembers; }
    public boolean isAllowPublicChannel() { return allowPublicChannel; }
    public String getDiscordToken() { return discordToken; }
    public boolean isDiscordPublishEnabled() { return discordPublishEnabled; }
    public List<String> getDiscordPublishDestinations() { return discordPublishDestinations; }
    public List<String> getChannelIds() { return channelIds; }
    public List<String> getAllowedRoles() { return allowedRoles; }
    public List<String> getAllowedUsers() { return allowedUsers; }

    public String getLlmBaseUrl() { return llmBaseUrl; }
    public void setLlmBaseUrl(String url) { this.llmBaseUrl = url; }
    public String getLlmApiKey() { return llmApiKey; }
    public void setLlmApiKey(String key) { this.llmApiKey = key; }
    public String getLlmModel() { return llmModel; }
    public void setLlmModel(String model) { this.llmModel = model; }
    public double getLlmTemperature() { return llmTemperature; }
    public int getLlmMaxTokens() { return llmMaxTokens; }
    public boolean isAutoModelLimitsEnabled() { return autoModelLimits; }
    public boolean isWebSearchEnabled() { return webSearchEnabled; }
    public String getWebSearchProvider() { return webSearchProvider; }
    public boolean isJarInspectionEnabled() { return jarInspectionEnabled; }
    public int getLlmTimeoutSeconds() { return llmTimeoutSeconds; }
    public int getLlmStepDelayMs() { return llmStepDelayMs; }
    public int getEffectiveStepDelayMs() { return tigerMode ? 0 : llmStepDelayMs; }
    public String getLlmSystemPrompt() { return llmSystemPrompt; }

    public List<String> getAllowedDirectories() { return allowedDirectories; }
    public List<String> getForbiddenFiles() { return forbiddenFiles; }
    public boolean isBackupBeforeEdit() { return backupBeforeEdit; }
    public String getBackupFolder() { return backupFolder; }
    public int getMaxLogLines() { return maxLogLines; }
    public int getMaxIterations() { return maxIterations; }
    public int getMaxTaskDurationMinutes() { return maxTaskDurationMinutes; }
    public int getMaxToolArgumentChars() { return maxToolArgumentChars; }
    public boolean isDebugLogPayloads() { return debugLogPayloads; }
    public int getReactMaxParallelTasks() { return reactMaxParallelTasks; }
    public int getReactMaxToolCalls() { return reactMaxToolCalls; }
    public int getReactMaxModelCalls() { return reactMaxModelCalls; }
    public long getReactMaxTaskTokens() { return reactMaxTaskTokens; }
    public boolean isReactRetryTransientErrors() { return reactRetryTransientErrors; }
    public boolean isServerMapEnabled(){return serverMapEnabled;}
    public boolean isServerMapOwnerEnabled(){return serverMapOwnerEnabled;}
    public int getServerMapMaxEntries(){return serverMapMaxEntries;}
    public int getServerMapMaxChars(){return serverMapMaxChars;}
    public int getMaxHistoryMessages() { return maxHistoryMessages; }
    public ZoneId getDialogueZone() { return dialogueZone; }
    public boolean isDeveloperFeedbackEnabled() { return developerFeedbackEnabled; }
    public boolean isDocumentationEnabled() { return documentationEnabled; }
    public boolean isDocumentationNetworkAllowed() { return documentationNetworkAllowed; }
    public List<String> getDocumentationSources() { return documentationSources; }
    public int getCompactThreshold() { return compactThreshold; }
    public boolean isAutoCompactEnabled() { return autoCompactEnabled; }

    public boolean isTigerMode() { return tigerMode; }
    public void setTigerMode(boolean tiger) { this.tigerMode = tiger; }

    public int getPruningKeepRecentTools() { return pruningKeepRecentTools; }
    public boolean isPruningRetainReadConfigs() { return pruningRetainReadConfigs; }
    public int getPruningMaxToolChars() { return pruningMaxToolChars; }

    public boolean isQuotasEnabled() { return quotasEnabled; }
    public int getQuotaWindowHours() { return quotaWindowHours; }
    public long getQuotaDefaultLimit() { return quotaDefaultLimit; }
    public Map<String, Long> getQuotaCustomUsers() { return quotaCustomUsers; }
    public Map<String, Long> getQuotaCustomRoles() { return quotaCustomRoles; }

    // Вспомогательные методы
    @SuppressWarnings("unchecked")
    private static Map<String, Object> getSection(Map<String, Object> map, String key) {
        if (map == null) return Map.of();
        Object val = map.get(key);
        if (val instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return Map.of();
    }

    private static String getString(Map<String, Object> map, String key, String def) {
        if (map == null) return def;
        Object v = map.get(key);
        return v != null ? String.valueOf(v) : def;
    }

    private static boolean getBool(Map<String, Object> map, String key, boolean def) {
        if (map == null) return def;
        Object v = map.get(key);
        if (v instanceof Boolean b) return b;
        if (v != null) return Boolean.parseBoolean(v.toString());
        return def;
    }

    private static int getInt(Map<String, Object> map, String key, int def) {
        if (map == null) return def;
        Object v = map.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try { return Integer.parseInt(v.toString()); } catch (Exception ignored) {}
        }
        return def;
    }

    private static long getLong(Map<String, Object> map, String key, long def) {
        if (map == null) return def;
        Object v = map.get(key);
        if (v instanceof Number n) return n.longValue();
        if (v != null) {
            try { return Long.parseLong(v.toString()); } catch (Exception ignored) {}
        }
        return def;
    }

    private static double getDouble(Map<String, Object> map, String key, double def) {
        if (map == null) return def;
        Object v = map.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v != null) {
            try { return Double.parseDouble(v.toString()); } catch (Exception ignored) {}
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private static List<String> getStringList(Map<String, Object> map, String key) {
        if (map == null) return List.of();
        Object v = map.get(key);
        if (v instanceof List<?> list) {
            List<String> res = new ArrayList<>();
            for (Object item : list) {
                if (item != null) res.add(String.valueOf(item));
            }
            return Collections.unmodifiableList(res);
        }
        return List.of();
    }
}
