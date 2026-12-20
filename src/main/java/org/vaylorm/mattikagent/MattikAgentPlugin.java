package org.vaylorm.mattikagent;

import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.commands.AgentCommand;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.diagnostics.AgentDebugLogger;
import org.vaylorm.mattikagent.discord.DiscordManager;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.quota.TokenQuotaManager;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.ServerCommandDispatcher;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import org.vaylorm.mattikagent.tools.impl.*;

import java.io.File;

/**
 * Главный плагин MattikAgent для Paper 1.21.1.
 * Чистая, монолитная и высокопроизводительная архитектура без утечек памяти.
 */
public class MattikAgentPlugin extends JavaPlugin implements Listener {

    private volatile AgentConfig agentConfig;
    private File serverRoot;

    private SecurityManager securityManager;
    private BackupManager backupManager;
    private org.vaylorm.mattikagent.skills.SkillManager skillManager;
    private ToolRegistry toolRegistry;
    private LLMClient llmClient;
    private AgentEngine agentEngine;
    private TokenQuotaManager quotaManager;
    private DiscordManager discordManager;
    private AgentDebugLogger debugLogger;
    private FeatureOperations featureOperations;

    @Override
    public void onEnable() {
        getLogger().info("========================================");
        getLogger().info("  Инициализация MattikAgent v" + getPluginMeta().getVersion());
        getLogger().info("  Агентная среда для администрирования");
        getLogger().info("========================================");

        // 1. Конфигурация
        saveDefaultConfig();
        migrateConfiguration();
        loadConfiguration();

        // 2. Файловый корень сервера
        File dataFolder = getDataFolder().getAbsoluteFile();
        File pluginsFolder = dataFolder.getParentFile();
        this.serverRoot = pluginsFolder != null ? pluginsFolder.getParentFile() : null;
        if (this.serverRoot == null) {
            this.serverRoot = new File(".").getAbsoluteFile();
        }

        // 3. Инициализация подсистем
        this.securityManager = new SecurityManager(serverRoot, agentConfig);
        this.backupManager = new BackupManager(
                serverRoot,
                agentConfig.getBackupFolder(),
                agentConfig.isBackupBeforeEdit(),
                getLogger()
        );
        this.skillManager = new org.vaylorm.mattikagent.skills.SkillManager(serverRoot);

        this.toolRegistry = new ToolRegistry();
        registerTools();

        this.debugLogger = new AgentDebugLogger(serverRoot, agentConfig, getLogger());
        this.llmClient = new LLMClient(agentConfig, getLogger(), debugLogger);
        this.agentEngine = new AgentEngine(llmClient, toolRegistry, agentConfig, getLogger(), serverRoot, debugLogger);

        this.featureOperations = new FeatureOperations(this);
        this.agentEngine.setEvidenceRecall(featureOperations::recall);
        this.featureOperations.start();

        this.quotaManager = new TokenQuotaManager(agentConfig, serverRoot, getLogger());
        this.discordManager = new DiscordManager(this, agentConfig, agentEngine, securityManager, quotaManager, getLogger());

        // 4. Запуск Discord
        this.discordManager.start();

        // 5. Регистрация событий и команд
        getServer().getPluginManager().registerEvents(this, this);

        AgentCommand agentCmd = new AgentCommand(this, agentEngine);
        var cmd = getCommand("agent");
        if (cmd != null) {
            cmd.setExecutor(agentCmd);
            cmd.setTabCompleter(agentCmd);
        } else {
            getLogger().warning("Команда /agent не найдена в plugin.yml!");
        }

        getLogger().info("✔ MattikAgent успешно запущен! Зарегистрировано инструментов: " + toolRegistry.getAll().size());
    }

    private void registerTools() {
        ServerCommandDispatcher dispatcher = cmd -> ExecuteCommandTool.dispatchBukkitCommand(this, serverRoot, cmd).output();

        toolRegistry.register(new ReadConfigTool(securityManager));
        toolRegistry.register(new ListDirectoryTool(securityManager, serverRoot));
        toolRegistry.register(new SearchFilesTool(securityManager, serverRoot));
        toolRegistry.register(new GrepFilesTool(securityManager, serverRoot));
        toolRegistry.register(new EditFileTool(securityManager, backupManager, dispatcher));
        toolRegistry.register(new WriteConfigTool(securityManager, backupManager, dispatcher));
        toolRegistry.register(new DeleteFileTool(securityManager, backupManager));
        toolRegistry.register(new RollbackFileTool(securityManager, backupManager, dispatcher));
        toolRegistry.register(new PatchYamlConfigTool(securityManager, backupManager));
        toolRegistry.register(new PluginControlTool(this));
        toolRegistry.register(new GetServerStatsTool(this));
        toolRegistry.register(new GetServerLogsTool(serverRoot, agentConfig));
        toolRegistry.register(new ExecuteCommandTool(this));
        toolRegistry.register(new PlayerActionTool(this));
        toolRegistry.register(new InspectArchiveTool(securityManager));
        toolRegistry.register(new LoadSkillTool(skillManager));
        toolRegistry.register(new SaveSkillTool(skillManager));
        DeveloperFeedbackTool.registerIfEnabled(toolRegistry, getDataFolder().toPath(),
                () -> agentConfig.isDeveloperFeedbackEnabled());
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        if (discordManager != null && !discordManager.isConnected()) {
            getLogger().info("[MattikAgent] Сервер загружен (ServerLoadEvent), проверка подключения Discord...");
            discordManager.start();
        }
    }

    private void migrateConfiguration() {
        var config = getDataFolder().toPath().resolve("config.yml");
        try (var defaults = getResource("config.yml")) {
            var result = org.vaylorm.mattikagent.config.ConfigMigration.apply(config, defaults);
            if (result.added() > 0) {
                getLogger().info("Добавлено полей в config.yml: " + result.added()
                        + ". Резервная копия: " + result.backup().getFileName());
            }
        } catch (java.io.IOException | RuntimeException e) {
            // Do not log YAML parser messages: they may contain tokens or API keys.
            getLogger().warning("Не удалось автоматически дополнить config.yml. Проверьте синтаксис YAML и права на запись.");
        }
    }

    private void loadConfiguration() {
        reloadConfig();
        File configFile = new File(getDataFolder(), "config.yml");
        this.agentConfig = AgentConfig.fromFile(configFile);
    }

    public void reloadAgentConfig() {
        loadConfiguration();
        if (securityManager != null) {
            securityManager.updateConfig(agentConfig);
        }
        if (quotaManager != null) {
            quotaManager.updateConfig(agentConfig);
        }
        if (llmClient != null && agentEngine != null) {
            this.llmClient = new LLMClient(agentConfig, getLogger(), debugLogger);
            this.agentEngine.updateComponents(llmClient, toolRegistry, agentConfig);
        }
        getLogger().info("✔ Конфигурация MattikAgent (LLM, песочница, квоты) перезагружена на лету.");
    }

    public void setModel(String modelName) {
        if (agentConfig != null) {
            agentConfig.setLlmModel(modelName);
        }
        getConfig().set("llm.model", modelName);
        saveConfig();
        if (llmClient != null && agentEngine != null) {
            this.llmClient = new LLMClient(agentConfig, getLogger(), debugLogger);
            this.agentEngine.updateComponents(llmClient, toolRegistry, agentConfig);
        }
        getLogger().info("[MattikAgent] Модель LLM переключена на: " + modelName);
    }

    @Override
    public void onDisable() {
        if (featureOperations != null) featureOperations.close();
        getLogger().info("Отключение MattikAgent...");
        if (discordManager != null) {
            discordManager.shutdown();
        }
        if (agentEngine != null) {
            agentEngine.shutdown();
        }
        if (quotaManager != null) {
            quotaManager.saveToDisk();
        }
        if (agentEngine != null) {
            agentEngine.saveSessionsToDisk();
        }
        if (debugLogger != null) {
            debugLogger.close();
        }
        getLogger().info("MattikAgent успешно остановлен.");
    }

    public AgentConfig getAgentConfig() {
        return agentConfig;
    }

    public BackupManager getBackupManager() {
        return backupManager;
    }

    public TokenQuotaManager getQuotaManager() {
        return quotaManager;
    }

    public AgentEngine getAgentEngine() {
        return agentEngine;
    }

    public DiscordManager getDiscordManager() {
        return discordManager;
    }

    public ToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    /** Корень сервера (папка, где лежит plugins/ и server.properties). */
    public File getServerRoot() {
        return serverRoot;
    }

    /** Резолвит относительный путь от корня сервера (а не от рабочей директории JVM). */
    public File resolveServerPath(String relativePath) {
        File root = serverRoot != null ? serverRoot : new File(".").getAbsoluteFile();
        return new File(root, relativePath);
    }
}
