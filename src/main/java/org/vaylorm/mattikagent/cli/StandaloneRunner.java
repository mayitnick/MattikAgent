package org.vaylorm.mattikagent.cli;

import org.vaylorm.mattikagent.agent.AgentEngine;
import org.vaylorm.mattikagent.agent.AgentProgressListener;
import org.vaylorm.mattikagent.agent.QueryResult;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.diagnostics.AgentDebugLogger;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.rcon.RconClient;
import org.vaylorm.mattikagent.security.BackupManager;
import org.vaylorm.mattikagent.security.SecurityManager;
import org.vaylorm.mattikagent.tools.ToolRegistry;
import org.vaylorm.mattikagent.tools.impl.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.logging.ConsoleHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/**
 * Автономный консольный раннер (Standalone CLI Runner) для MattikAgent.
 * Запускается без Minecraft сервера за доли секунды:
 * java -jar mattik-agent.jar --dir "D:/MinecraftServer"
 */
public class StandaloneRunner {

    // ANSI цвета для терминала
    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String GOLD = "\u001B[33m";
    private static final String CYAN = "\u001B[36m";
    private static final String GREEN = "\u001B[32m";
    private static final String RED = "\u001B[31m";
    private static final String GRAY = "\u001B[90m";
    private static final String MAGENTA = "\u001B[35m";

    public static void main(String[] args) {
        try {
            System.setOut(new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8));
            System.setErr(new java.io.PrintStream(System.err, true, StandardCharsets.UTF_8));
        } catch (Exception ignored) {}

        String dirPath = ".";
        String modeOverride = null;
        String modelOverride = null;
        String baseUrlOverride = null;
        String apiKeyOverride = null;
        String sessionOverride = "cli_admin";

        for (int i = 0; i < args.length; i++) {
            if ((args[i].equals("--dir") || args[i].equals("-d")) && i + 1 < args.length) {
                dirPath = args[++i];
            } else if (args[i].equals("--mode") && i + 1 < args.length) {
                modeOverride = args[++i];
            } else if (args[i].equals("--model") && i + 1 < args.length) {
                modelOverride = args[++i];
            } else if (args[i].equals("--base-url") && i + 1 < args.length) {
                baseUrlOverride = args[++i];
            } else if (args[i].equals("--api-key") && i + 1 < args.length) {
                apiKeyOverride = args[++i];
            } else if (args[i].equals("--session") && i + 1 < args.length) {
                sessionOverride = args[++i];
            }
        }

        File serverRoot = new File(dirPath).getAbsoluteFile();
        Logger logger = Logger.getLogger("MattikAgentCLI");
        logger.setUseParentHandlers(false);
        ConsoleHandler handler = new ConsoleHandler();
        handler.setLevel(Level.WARNING);
        handler.setFormatter(new SimpleFormatter());
        logger.addHandler(handler);

        // Загрузка конфигурации
        File configFile = new File(serverRoot, "plugins/MattikAgent/config.yml");
        AgentConfig config = AgentConfig.fromFile(configFile);

        if (modeOverride != null) {
            config.setTigerMode(modeOverride.equalsIgnoreCase("tiger"));
        }
        if (modelOverride != null) {
            config.setLlmModel(modelOverride);
        }
        if (baseUrlOverride != null) {
            config.setLlmBaseUrl(baseUrlOverride);
        }
        if (apiKeyOverride != null) {
            config.setLlmApiKey(apiKeyOverride);
        }

        // Авто-детекция RCON
        File serverPropsFile = new File(serverRoot, "server.properties");
        RconClient rcon = RconClient.fromServerProperties(serverPropsFile);
        boolean rconOnline = false;
        if (rcon != null) {
            try {
                rcon.connect();
                rconOnline = true;
            } catch (Exception e) {
                // RCON сервер пока не запущен, оставляем rcon объект для авто-переподключения
            }
        }

        // Инициализация инструментов
        SecurityManager security = new SecurityManager(serverRoot, config);
        BackupManager backup = new BackupManager(serverRoot, config.getBackupFolder(), config.isBackupBeforeEdit(), logger);
        AgentDebugLogger debugLogger = new AgentDebugLogger(serverRoot, config, logger);
        org.vaylorm.mattikagent.skills.SkillManager skillManager = new org.vaylorm.mattikagent.skills.SkillManager(serverRoot);

        ToolRegistry tools = new ToolRegistry();
        org.vaylorm.mattikagent.tools.ServerCommandDispatcher dispatcher = (rcon != null) ? rcon::sendCommand : null;
        tools.register(new ReadConfigTool(security));
        tools.register(new org.vaylorm.mattikagent.tools.impl.ValidateArtifactTool(security));
        tools.register(new WriteConfigTool(security, backup, dispatcher));
        tools.register(new EditFileTool(security, backup, dispatcher));
        tools.register(new PatchYamlConfigTool(security, backup));
        tools.register(new DeleteFileTool(security, backup));
        tools.register(new RollbackFileTool(security, backup, dispatcher));
        tools.register(new ListDirectoryTool(security, serverRoot));
        tools.register(new SearchFilesTool(security, serverRoot));
        tools.register(new GrepFilesTool(security, serverRoot));
        tools.register(new InspectArchiveTool(security));
        tools.register(new GetServerLogsTool(serverRoot, config));
        tools.register(new RconExecuteCommandTool(rcon));
        tools.register(new RconPluginControlTool(rcon));
        tools.register(new RconServerStatsTool(rcon));
        tools.register(new RconPlayerActionTool(rcon));
        tools.register(new LoadSkillTool(skillManager));
        tools.register(new SaveSkillTool(skillManager));
        tools.register(new FindSkillsTool(skillManager));
        org.vaylorm.mattikagent.documentation.DocumentationTools.register(tools, () -> config);
        if (config.isJarInspectionEnabled())
            org.vaylorm.mattikagent.jarinspection.JarInspectionTools.register(tools, serverRoot, () -> config.isJarInspectionEnabled());
        if (config.isWebSearchEnabled())
            org.vaylorm.mattikagent.websearch.WebSearchTools.register(tools, () -> config.isWebSearchEnabled(), () -> config.getWebSearchProvider());

        LLMClient llmClient = new LLMClient(config, logger, debugLogger);
        AgentEngine engine = new AgentEngine(llmClient, tools, config, logger, serverRoot, debugLogger);

        printBanner(serverRoot, config, rcon, rconOnline, tools.getAll().size());

        BufferedReader reader;
        if (System.console() != null) {
            reader = new BufferedReader(System.console().reader());
        } else {
            reader = new BufferedReader(new InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
        }
        String sessionId = sessionOverride;

        while (true) {
            try {
                System.out.print("\n" + GOLD + BOLD + "Вай > " + RESET);
                String line = reader.readLine();
                if (line == null) break;
                line = line.trim();
                if (line.isEmpty()) continue;

                if (line.equalsIgnoreCase("/exit") || line.equalsIgnoreCase("/quit") || line.equalsIgnoreCase("exit")) {
                    System.out.println(GREEN + "До скорой встречи, Вай! Хвостик машет на прощание~" + RESET);
                    break;
                }

                if (line.startsWith("/")) {
                    handleCommand(line, config, engine, rcon, tools, sessionId);
                    continue;
                }

                System.out.println(GRAY + "⏳ Сенко думает и планирует шаги..." + RESET);

                AgentProgressListener progressListener = (status, steps) -> {
                    if (status != null && status.startsWith("💭")) {
                        System.out.println(GRAY + "  " + status + RESET);
                        return;
                    }
                    if (steps != null && !steps.isEmpty()) {
                        var last = steps.get(steps.size() - 1);
                        String icon = last.success() ? GREEN + "✔" : RED + "✖";
                        System.out.println(GRAY + "  " + icon + " [" + last.toolName() + "]" +
                                (last.target().isEmpty() ? "" : " → " + last.target()) +
                                (last.resultBrief().isEmpty() ? "" : ": " + last.resultBrief()) + RESET);
                    }
                };

                QueryResult result = engine.processQueryWithResult(sessionId, line, "CLI Admin", progressListener).join();

                System.out.println("\n" + CYAN + BOLD + "🦊 Сенко-сан:" + RESET);
                System.out.println(result.content());

                double sec = result.durationMs() / 1000.0;
                long totalTok = result.promptTokens() + result.completionTokens();
                System.out.println("\n" + GRAY + "──────────────────────────────────────────────────" + RESET);
                System.out.println(GRAY + String.format("⏱ %.1fс | 🐾 Шагов: %d | 🪙 Токены: in %d, out %d (всего: %d)",
                        sec, result.steps().size(), result.promptTokens(), result.completionTokens(), totalTok) + RESET);

            } catch (Exception e) {
                System.out.println(RED + "❌ Ошибка: " + e.getMessage() + RESET);
            }
        }

        if (rcon != null) {
            rcon.close();
        }
        engine.saveSessionsToDisk();
        debugLogger.close();
    }

    private static void handleCommand(String line, AgentConfig config, AgentEngine engine,
                                      RconClient rcon, ToolRegistry tools, String sessionId) {
        String[] parts = line.split("\\s+", 2);
        String cmd = parts[0].toLowerCase();
        String arg = parts.length > 1 ? parts[1].trim() : "";

        switch (cmd) {
            case "/help" -> {
                System.out.println(GOLD + "📋 Доступные команды CLI:" + RESET);
                System.out.println(YELLOW("/mode [tiger|economy]") + " - переключить режим работы агента");
                System.out.println(YELLOW("/model [название]") + " - сменить активную модель LLM");
                System.out.println(YELLOW("/skills") + " - список изученных навыков и канонов");
                System.out.println(YELLOW("/skill <название>") + " - просмотр канона и рецепта навыка");
                System.out.println(YELLOW("/rcon <команда>") + " - выполнить прямую команду на сервере Minecraft");
                System.out.println(YELLOW("/clear") + " - сбросить текущую историю диалога");
                System.out.println(YELLOW("/compact") + " - принудительно сжать контекст диалога");
                System.out.println(YELLOW("/status") + " - статус конфигурации, токенов и инструментов");
                System.out.println(YELLOW("/exit") + " - выход из агента");
            }
            case "/mode" -> {
                if (arg.isEmpty()) {
                    System.out.println(CYAN + "Текущий режим: " + (config.isTigerMode() ? "🐯 TIGER (Full Cache)" : "🍃 ECONOMY (Turn Pruning)") + RESET);
                    return;
                }
                boolean tiger = arg.equalsIgnoreCase("tiger");
                config.setTigerMode(tiger);
                System.out.println(GREEN + "✔ Режим переключен на: " + (tiger ? "🐯 TIGER (Append-Only, 90% кэш)" : "🍃 ECONOMY (Turn Pruning)") + RESET);
            }
            case "/model" -> {
                if (arg.isEmpty()) {
                    System.out.println(CYAN + "Текущая модель: " + config.getLlmModel() + RESET);
                    return;
                }
                config.setLlmModel(arg);
                System.out.println(GREEN + "✔ Модель переключена на: " + arg + RESET);
            }
            case "/rcon" -> {
                if (arg.isEmpty()) {
                    System.out.println(RED + "Использование: /rcon <команда консоли сервера>" + RESET);
                    return;
                }
                if (rcon == null) {
                    System.out.println(RED + "RCON не настроен в server.properties." + RESET);
                    return;
                }
                try {
                    String resp = rcon.sendCommand(arg);
                    System.out.println(GREEN + "[RCON Вывод]:\n" + (resp.isEmpty() ? "(выполнено)" : resp) + RESET);
                } catch (Exception e) {
                    System.out.println(RED + "RCON сбой: " + e.getMessage() + RESET);
                }
            }
            case "/skills" -> {
                var list = engine.getSkillManager().listSkills();
                if (list.isEmpty()) {
                    System.out.println(GOLD + "📚 База навыков пока пуста." + RESET);
                    return;
                }
                System.out.println(GOLD + "📚 Доступные навыки агента (" + list.size() + " шт.):" + RESET);
                for (var s : list) {
                    System.out.println(CYAN + "  • " + s.name() + " [" + s.status() + "]" + RESET + GRAY + " — " + s.description() + RESET);
                }
                System.out.println(GRAY + "Просмотр рецепта: /skill <название>" + RESET);
            }
            case "/skill" -> {
                if (arg.isEmpty()) {
                    System.out.println(RED + "Использование: /skill <название>" + RESET);
                    return;
                }
                var skill = engine.getSkillManager().loadSkill(arg);
                if (skill == null) {
                    System.out.println(RED + "Скилл '" + arg + "' не найден." + RESET);
                    return;
                }
                System.out.println(GOLD + "📖 Навык " + arg + " [" + skill.info().status() + "] версия " + skill.info().version().substring(0, 12) + ":\n" + RESET + skill.content());
            }
            case "/skillverify" -> {
                String[] reviewParts = arg.split("\\s+", 3);
                if (reviewParts.length != 3) {
                    System.out.println(GOLD + "Просмотри /skill <id>, затем /skillverify <id> <версия> <доказательство проверки>" + RESET);
                    return;
                }
                var review = engine.getSkillManager().verify(reviewParts[0], reviewParts[1], "local-operator", reviewParts[2]);
                System.out.println((review.success() ? GREEN + "Навык подтверждён." : RED + review.error()) + RESET);
            }
            case "/clear" -> {
                engine.clearSession(sessionId);
                System.out.println(GREEN + "🧹 Контекст диалога очищен!" + RESET);
            }
            case "/compact" -> {
                String res = engine.compactSession(sessionId);
                System.out.println(GREEN + res + RESET);
            }
            case "/status" -> {
                System.out.println(GOLD + "🦊 Статус MattikAgent CLI:" + RESET);
                System.out.println("  • Режим: " + (config.isTigerMode() ? "🐯 TIGER (Prompt Caching)" : "🍃 ECONOMY"));
                System.out.println("  • Модель: " + config.getLlmModel() + " (" + config.getLlmBaseUrl() + ")");
                System.out.println("  • RCON: " + (rcon != null && rcon.isConnected() ? GREEN + "Подключен ✔" : RED + "Оффлайн ✖") + RESET);
                System.out.println("  • Инструментов: " + tools.getAll().size());
                System.out.println("  • Сообщений в сессии: " + engine.getHistorySize(sessionId));
            }
            default -> System.out.println(RED + "Неизвестная команда. Введите /help" + RESET);
        }
    }

    private static String YELLOW(String s) {
        return GOLD + s + RESET;
    }

    private static void printBanner(File root, AgentConfig config, RconClient rcon, boolean rconOnline, int toolCount) {
        System.out.println(GOLD + BOLD);
        System.out.println("   /\\_/\\    🦊 MattikAgent — Standalone CLI");
        System.out.println("  ( o.o )   Заботливый автономный DevOps-агент для Minecraft");
        System.out.println("   > ^ <    Paper 1.21.1 / Java 21");
        System.out.println(RESET);
        System.out.println(GRAY + "────────────────────────────────────────────────────────────" + RESET);
        System.out.println(CYAN + "📁 Серверная папка: " + RESET + root.getPath());
        System.out.println(CYAN + "⚙  Режим работы:    " + RESET + (config.isTigerMode() ? "🐯 TIGER (Максимум кэша и скорости)" : "🍃 ECONOMY (Экономия токенов)"));
        System.out.println(CYAN + "🧠 Модель LLM:      " + RESET + config.getLlmModel() + " @ " + config.getLlmBaseUrl());
        System.out.println(CYAN + "🔌 RCON Шлюз:       " + RESET + (rconOnline ? GREEN + "Подключен (127.0.0.1:" + rcon.getPort() + ") ✔" : (rcon != null ? YELLOW("Готов к подключению (ожидает старта сервера)") : GRAY + "Отключен в server.properties")));
        System.out.println(CYAN + "🛠  Инструментов:    " + RESET + toolCount + " шт. (файлы, конфиги, скрипты, RCON)");
        System.out.println(GRAY + "────────────────────────────────────────────────────────────" + RESET);
        System.out.println(GRAY + "Введите запрос для агента или /help для справки по командам." + RESET);
    }
}
