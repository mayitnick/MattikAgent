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
    private AgentCommand agentCommand;
    private volatile org.vaylorm.mattikagent.linked.LinkedTaskContinuity linkedContinuity;
    private volatile org.vaylorm.mattikagent.linked.PaperLinkedAdminBridge linkedHud;
    private AgentDebugLogger debugLogger;
    private volatile org.vaylorm.mattikagent.diagnostics.DeveloperPanel developerPanel;
    private final org.vaylorm.mattikagent.diagnostics.InteractivePanelCommandGate panelGate = new org.vaylorm.mattikagent.diagnostics.InteractivePanelCommandGate();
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
        startDeveloperPanel();
        this.llmClient = new LLMClient(agentConfig, getLogger(), debugLogger);
        this.agentEngine = new AgentEngine(llmClient, toolRegistry, agentConfig, getLogger(), serverRoot, debugLogger);
        this.agentEngine.setServerGrounding(()->{
            try{return org.vaylorm.mattikagent.tools.PaperMainThreadExecutor.call(this,
                    ()->org.vaylorm.mattikagent.tools.PluginGrounding.snapshot(serverRoot,securityManager,agentConfig));}
            catch(Exception unavailable){return "Installed plugin availability unknown; use plugin_control list before choosing plugin commands.";}
        });

        this.featureOperations = new FeatureOperations(this);
        this.agentEngine.setEvidenceRecall(featureOperations::recall);
        this.featureOperations.start();

        this.quotaManager = new TokenQuotaManager(agentConfig, serverRoot, getLogger());
        this.discordManager = new DiscordManager(this, agentConfig, agentEngine, securityManager, quotaManager, getLogger());

        // 4. Запуск Discord
        this.agentCommand = new AgentCommand(this, agentEngine);
        configureLinkedBridge();
        this.discordManager.start();

        // 5. Регистрация событий и команд
        getServer().getPluginManager().registerEvents(this, this);

        AgentCommand agentCmd = agentCommand;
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
        ServerCommandDispatcher dispatcher = new ServerCommandDispatcher() {
            @Override public String dispatch(String command) throws Exception {
                return dispatchWithEvidence(command).output();
            }
            @Override public Receipt dispatchWithEvidence(String command) throws Exception {
                var outcome = ExecuteCommandTool.dispatchBukkitCommand(MattikAgentPlugin.this, serverRoot, command);
                return new Receipt(outcome.requireDispatchedOutput(), outcome.unattributedLogTail());
            }
        };

        toolRegistry.register(new ReadConfigTool(securityManager));
        toolRegistry.register(new org.vaylorm.mattikagent.tools.impl.ValidateArtifactTool(securityManager));
        toolRegistry.register(new ListDirectoryTool(securityManager, serverRoot));
        toolRegistry.register(new SearchFilesTool(securityManager, serverRoot));
        toolRegistry.register(new GrepFilesTool(securityManager, serverRoot));
        toolRegistry.register(new EditFileTool(securityManager, backupManager, dispatcher));
        toolRegistry.register(new WriteConfigTool(securityManager, backupManager, dispatcher));
        toolRegistry.register(new DeleteFileTool(securityManager, backupManager));
        toolRegistry.register(new RollbackFileTool(securityManager, backupManager, dispatcher));
        toolRegistry.register(new PatchYamlConfigTool(securityManager, backupManager));
        toolRegistry.register(new PluginControlTool(this));
        toolRegistry.register(new InspectEiAccessTool(this));
        toolRegistry.register(new GetServerStatsTool(this));
        toolRegistry.register(new GetServerLogsTool(serverRoot, agentConfig));
        toolRegistry.register(new ExecuteCommandTool(this));
        toolRegistry.register(new PlayerActionTool(this));
        toolRegistry.register(new InspectArchiveTool(securityManager));
        toolRegistry.register(new LoadSkillTool(skillManager));
        toolRegistry.register(new SaveSkillTool(skillManager));
        toolRegistry.register(new FindSkillsTool(skillManager));
        org.vaylorm.mattikagent.documentation.DocumentationTools.register(toolRegistry, () -> agentConfig);
        if (agentConfig.isJarInspectionEnabled())
            org.vaylorm.mattikagent.jarinspection.JarInspectionTools.register(toolRegistry, serverRoot, () -> agentConfig.isJarInspectionEnabled());
        if (agentConfig.isWebSearchEnabled())
            org.vaylorm.mattikagent.websearch.WebSearchTools.register(toolRegistry, () -> agentConfig.isWebSearchEnabled(), () -> agentConfig.getWebSearchProvider());
        DeveloperFeedbackTool.registerIfEnabled(toolRegistry, getDataFolder().toPath(),
                () -> agentConfig.isDeveloperFeedbackEnabled());
    }

    @EventHandler(priority=org.bukkit.event.EventPriority.MONITOR,ignoreCancelled=true)
    public void onInteractiveConsoleCommand(org.bukkit.event.server.ServerCommandEvent event){
        if(event.getSender()==org.bukkit.Bukkit.getConsoleSender()&&!(event instanceof org.bukkit.event.server.RemoteServerCommandEvent)
                &&!ExecuteCommandTool.isAgentDispatchInProgress())panelGate.offer("console",event.getCommand());
    }
    @EventHandler(priority=org.bukkit.event.EventPriority.MONITOR,ignoreCancelled=true)
    public void onInteractivePlayerCommand(org.bukkit.event.player.PlayerCommandPreprocessEvent event){
        var player=event.getPlayer();
        if(player.hasPermission("mattikagent.admin")&&player.hasPermission("mattikagent.webpanel")
                &&!ExecuteCommandTool.isAgentDispatchInProgress())panelGate.offer(player.getUniqueId().toString(),event.getMessage());
    }
    public boolean consumeInteractivePanelCommand(org.bukkit.command.CommandSender sender,String[] args){
        String actor=sender instanceof org.bukkit.entity.Player p?p.getUniqueId().toString():
                sender==org.bukkit.Bukkit.getConsoleSender()?"console":null;
        return actor!=null&&panelGate.consume(actor,args);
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
        if (agentCommand != null) agentCommand.clearPrivateChat();
        configureLinkedBridge();
        startDeveloperPanel();
        // Documentation reads current configuration via supplier. Register on a
        // live enable too, retaining the existing bounded cache when present.
        if (toolRegistry != null && agentConfig.isDocumentationEnabled() && toolRegistry.get("search_docs") == null)
            org.vaylorm.mattikagent.documentation.DocumentationTools.register(toolRegistry, () -> agentConfig);
        if (toolRegistry != null && agentConfig.isJarInspectionEnabled() && toolRegistry.get("list_plugin_jars") == null)
            org.vaylorm.mattikagent.jarinspection.JarInspectionTools.register(toolRegistry, serverRoot, () -> agentConfig.isJarInspectionEnabled());
        if (toolRegistry != null && agentConfig.isWebSearchEnabled() && toolRegistry.get("web_search") == null)
            org.vaylorm.mattikagent.websearch.WebSearchTools.register(toolRegistry, () -> agentConfig.isWebSearchEnabled(), () -> agentConfig.getWebSearchProvider());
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

    private synchronized void configureLinkedBridge() {
        boolean enabled = agentConfig != null && agentConfig.isLinkedAdminEnabled()
                && agentConfig.isDiscordEnabled() && agentConfig.isUseDiscordSrv()
                && getServer().getPluginManager().isPluginEnabled("DiscordSRV");
        if (!enabled) { closeLinkedBridge(); return; }
        if (linkedHud != null || agentCommand == null) return;
        try {
            var continuity = new org.vaylorm.mattikagent.linked.LinkedTaskContinuity(
                    new org.vaylorm.mattikagent.linked.VerifiedAccountLinks(
                            new org.vaylorm.mattikagent.linked.DiscordSrvLinkDirectory()),
                    new org.vaylorm.mattikagent.linked.DiscordSrvScopeAccess(this::getAgentConfig),
                    () -> getAgentConfig().isLinkedAdminEnabled());
            var hud = new org.vaylorm.mattikagent.linked.PaperLinkedAdminBridge(this, continuity,
                    () -> getAgentConfig().isLinkedAdminEnabled(), agentCommand::hasLocalTask);
            linkedContinuity = continuity;
            linkedHud = hud;
        } catch (RuntimeException | LinkageError unavailable) {
            closeLinkedBridge();
            getLogger().warning("Optional linked Discord admin bridge unavailable: " + unavailable.getClass().getSimpleName());
        }
    }

    private synchronized void closeLinkedBridge() {
        var hud = linkedHud;
        linkedHud = null;
        var continuity = linkedContinuity;
        linkedContinuity = null;
        if (hud != null) hud.close();
        else if (continuity != null) continuity.clear();
    }

    public org.vaylorm.mattikagent.linked.PaperLinkedAdminBridge getLinkedHud() { return linkedHud; }
    public org.vaylorm.mattikagent.linked.LinkedTaskContinuity getLinkedContinuity() { return linkedContinuity; }

    @Override
    public void onDisable() {
        closeLinkedBridge();
        if (agentCommand != null) agentCommand.closePrivateChat();
        stopDeveloperPanel();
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

    private void stopDeveloperPanel(){
        if(debugLogger!=null)debugLogger.setDeveloperPanel(null);
        var panel=developerPanel;developerPanel=null;if(panel!=null)panel.close();
    }
    private void startDeveloperPanel(){
        stopDeveloperPanel();
        if(!getConfig().getBoolean("developer_panel.enabled",false))return;
        try{
            developerPanel=org.vaylorm.mattikagent.diagnostics.DeveloperPanel.start(
                    getConfig().getInt("developer_panel.port",18777),getConfig().getInt("developer_panel.max_events",400),
                    getConfig().getInt("developer_panel.retention_seconds",900),getConfig().getInt("developer_panel.duration_minutes",60),
                    getConfig().getBoolean("developer_panel.include_context_shape",false),
                    System.getenv("MATTIK_AGENT_PANEL_TOKEN"),getConfig().getString("developer_panel.external_https_origin",""));
            debugLogger.setDeveloperPanel(developerPanel);
            getLogger().info("Developer panel started on IPv4 loopback; temporary read-only metadata access.");
        }catch(Exception e){
            getLogger().warning("Developer panel unavailable: check local port, configured HTTPS origin and optional MATTIK_AGENT_PANEL_TOKEN.");
        }
    }
    public org.vaylorm.mattikagent.diagnostics.DeveloperPanel getDeveloperPanel(){return developerPanel;}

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
