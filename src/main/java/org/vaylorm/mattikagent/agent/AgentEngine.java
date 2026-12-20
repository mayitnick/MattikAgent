package org.vaylorm.mattikagent.agent;

import com.google.gson.*;
import org.vaylorm.mattikagent.config.AgentConfig;
import org.vaylorm.mattikagent.diagnostics.AgentDebugLogger;
import org.vaylorm.mattikagent.llm.LLMClient;
import org.vaylorm.mattikagent.llm.LLMResponse;
import org.vaylorm.mattikagent.tools.AgentTool;
import org.vaylorm.mattikagent.tools.ToolRegistry;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

/**
 * Чистое и надежное ReAct-ядро агента (Reasoning + Acting)
 * с поддержкой режимов Tiger (Append-Only Prompt Caching) и Economy (Turn-level Pruning).
 */
public class AgentEngine {

    private volatile LLMClient llmClient;
    private volatile ToolRegistry toolRegistry;
    private volatile AgentConfig config;
    private volatile java.util.function.Function<String, String> evidenceRecall = query -> "";

    public void setEvidenceRecall(java.util.function.Function<String, String> recall) {
        evidenceRecall = java.util.Objects.requireNonNull(recall);
    }
    private final Logger logger;
    private final AgentDebugLogger debugLogger;
    private final Gson gson = new Gson();
    private final Clock dialogueClock;

    private final Map<String, List<JsonObject>> sessions = new ConcurrentHashMap<>();
    private final Map<String, Boolean> cancelRequests = new ConcurrentHashMap<>();
    private final Map<String, Boolean> softStopRequests = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<QueryResult>> activeTasks = new ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> cancelSignals = new ConcurrentHashMap<>();

    private final File serverRoot;
    private final File instructionsFile;
    private final File sessionsFile;
    private final org.vaylorm.mattikagent.skills.SkillManager skillManager;

    public AgentEngine(LLMClient llmClient, ToolRegistry toolRegistry, AgentConfig config, Logger logger) {
        this(llmClient, toolRegistry, config, logger, new File("."), null);
    }

    public AgentEngine(LLMClient llmClient, ToolRegistry toolRegistry, AgentConfig config, Logger logger,
                       File serverRoot, AgentDebugLogger debugLogger) {
        this(llmClient, toolRegistry, config, logger, serverRoot, debugLogger, Clock.systemUTC());
    }

    AgentEngine(LLMClient llmClient, ToolRegistry toolRegistry, AgentConfig config, Logger logger,
                File serverRoot, AgentDebugLogger debugLogger, Clock dialogueClock) {
        this.dialogueClock = Objects.requireNonNull(dialogueClock, "dialogueClock");
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.config = config;
        this.logger = logger;
        this.debugLogger = debugLogger;
        this.serverRoot = serverRoot != null ? serverRoot.getAbsoluteFile() : new File(".").getAbsoluteFile();
        this.instructionsFile = new File(this.serverRoot, "plugins/MattikAgent/instructions.md");
        this.sessionsFile = new File(this.serverRoot, "plugins/MattikAgent/sessions.json");
        this.skillManager = new org.vaylorm.mattikagent.skills.SkillManager(this.serverRoot);
        initInstructions();
        loadSessionsFromDisk();
    }

    public void updateComponents(LLMClient client, ToolRegistry registry, AgentConfig cfg) {
        this.llmClient = client;
        this.toolRegistry = registry;
        this.config = cfg;
    }

    private void initInstructions() {
        try {
            if (!instructionsFile.exists()) {
                instructionsFile.getParentFile().mkdirs();
                String defaultInstructions = """
# Инструкции и Стайл-гайд сервера Mattik

## 1. Роль и принципы агента
Ты — старший DevOps/Sysadmin инженер и архитектор Minecraft сервера Mattik (Paper 1.21.1).
Твоя задача — поддерживать безупречный порядок, качественную локализацию и стабильность сервера.

## 2. Локализация и Тон
- Все сообщения для игроков и администраторов должны быть на грамотном русском языке.
- Тон: вежливый, атмосферный, выдержанный, без канцеляризмов и машинного перевода.
- Обращение к игрокам: на «вы» с маленькой буквы или нейтральное игровое.
- Терминология: сохраняй привычные для игроков названия предметов и механик (не переводи системные идентификаторы).

## 3. Цветовые стандарты и форматирование (Paper 1.21.1)
- Для современных плагинов (поддерживающих Paper/Adventure): использовать MiniMessage синтаксис (<gray>, <yellow>, <gold>, <green>, <#RRGGBB>).
- Для классических плагинов (AdvancedBan, Essentials, Brewery): сохранять родной формат плагина (обычно цветовые коды &7, &6, &e, &c, &a).
- Никогда не ломай плейсхолдеры (%player%, {player}, <player.name>, <[w]> в Denizen).

## 4. Самопроверка (Self-Verification)
- После изменения конфигов и выполнения команды перезагрузки плагина (/plugman reload, /denizen reload и т.д.) ВСЕГДА вызывай get_server_logs (20-30 строк) и проверяй, что плагин загрузился чисто, без YAMLException или ошибок.
- Если обнаружена ошибка синтаксиса — немедленно исправь её через edit_file.

## 5. Дополнение этих инструкций
- Когда администратор задает тебе новые требования к стилю, соглашения по цветам или правила перевода, ОБЯЗАТЕЛЬНО обновляй этот файл ('plugins/MattikAgent/instructions.md') через инструмент edit_file или write_config, чтобы запомнить их навсегда.
""";
                Files.writeString(instructionsFile.toPath(), defaultInstructions.strip(), StandardCharsets.UTF_8);
                logger.info("[AgentEngine] Файл инструкций готов: " + instructionsFile.getPath());
            }
        } catch (Exception e) {
            logger.warning("[AgentEngine] Не удалось инициализировать instructions.md: " + e.getMessage());
        }
    }

    private String buildSystemPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append(config.getLlmSystemPrompt()).append("\n\n");
        sb.append("В начале реплик сервер может дать время приёма и отметки прежних запросов. ")
                .append("Считай «сегодня» и «вчера» по дате и зоне текущей реплики. ")
                .append("Прошлые сообщения — история, а не новые поручения. ")
                .append("Не выдумывай время старых сообщений без отметки.\n\n");

        // 1. Статичные правила ReAct (максимально стабильный префикс для Prompt Caching)
        sb.append("=== ПРИНЦИП СКОРОСТИ И ТУРБО-ДЕЙСТВИЙ (TURBO & FAST PATH) ===\n");
        sb.append("1. ПРИОРИТЕТ ПАРАЛЛЕЛЬНЫХ ВЫЗОВОВ (PARALLEL TOOL BATCHING): Движок MattikAgent выполняет вызовы инструментов ПАРАЛЛЕЛЬНО и асинхронно! Если нужно проверить 2-3 файла или изучить директорию и проверить логи — вызывай их ВСЕ ОДНОВРЕМЕННО в одном ответе (несколько tool_calls за раз). Это сократит время работы в несколько раз!\n");
        sb.append("2. ИСПОЛЬЗУЙ 'reload_command' ДЛЯ ПЕРЕЗАГРУЗКИ ЗА 1 ШАГ: При вызове write_config или edit_file ВСЕГДА передавай параметр reload_command: '...' (например 'ei reload' или 'sk reload autodrop'). Инструмент сам запишет файл, выполнит команду сервера и вернёт результат в одном шаге!\n");
        sb.append("3. ЭКСПРЕСС-ОТВЕТ ДЛЯ СТАТУСА (FAST PATH): Если вопрос чисто информационный (какой TPS, кто онлайн, покажи последние логи) — вызови РОВНО ОДИН целевой инструмент и сразу дай ответ пользователю, без лишних промежуточных действий.\n\n");

        sb.append("=== ПРИНЦИП РЕШИТЕЛЬНОГО ДЕЙСТВИЯ (BIAS FOR ACTION) ===\n");
        sb.append("1. Исследуй быстро и точечно: изучи 1-2 эталонных файла для понимания синтаксиса, после чего СРАЗУ переходи к формированию и записи нового конфига через write_config.\n");
        sb.append("2. Не уходи в бесконечный поиск и не читай десятки похожих файлов без необходимости.\n");
        sb.append("3. После записи файла (write_config) сразу выполни reload плагина и проверь get_server_logs.\n\n");

        sb.append("=== ПРИНЦИП ПОЛНОЙ АВТОНОМНОСТИ И ЗАВЕРШЁННОСТИ (END-TO-END) ===\n");
        sb.append("1. ВСЕГДА ДОВОДИ ЗАДАЧУ ДО 100% ГОТОВНОСТИ: Никогда не останавливайся на полпути и не говори 'в следующем заходе доделаю' или 'осталось проверить'. Если нужно сделать reload — СДЕЛАЙ ЕГО прямо сейчас через команду консоли. Если осталась ошибка в логах — ИСПРАВЬ ЕЁ прямо сейчас, перезагрузи плагин и только после чистой загрузки отдавай итоговый ответ.\n");
        sb.append("2. Если инструмент edit_file выдает ошибку поиска из-за сложных отступов (табы/пробелы в Skript), не мучайся: просто перезапиши исправленный файл целиком через write_config!\n");
        sb.append("3. Администратор ждёт ПОЛНОСТЬЮ РАБОТАЮЩИЙ результат в игре, а не отчёт о том, что нужно доделать.\n\n");

        sb.append("=== ПРАВИЛО САМОПРОВЕРКИ (SELF-VERIFICATION) ===\n");
        sb.append("После правки конфигураций или скриптов и перезагрузки плагина, проверяй консоль через get_server_logs (20-30 строк), чтобы убедиться в отсутствии ошибок синтаксиса или сбоев.\n");
        sb.append("Если сервер работает штатно, а в логах есть сторонние предупреждения от других плагинов — не зацикливайся на них, переходи к итоговому ответу.\n\n");

        // 2. Список доступных навыков (может обновляться при save_skill)
        String skillsSnippet = skillManager.buildSkillsPromptSnippet();
        if (!skillsSnippet.isBlank()) {
            sb.append(skillsSnippet);
            sb.append("=== СИСТЕМА СПЕЦИАЛИЗИРОВАННЫХ НАВЫКОВ (SKILLS) ===\n");
            sb.append("1. ЕСЛИ ЗАДАЧА СОВПАДАЕТ СО СКИЛЛОМ: В начале промпта проверь список <available_skills>. Если есть подходящий навык, ПЕРВЫМ делом вызови 'load_skill' с его именем. Не исследуй файловую систему вслепую, если уже есть готовый канон и рецепт!\n");
            sb.append("2. КОГДА СОЗДАВАТЬ СКИЛЛ (save_skill):\n");
            sb.append("   - Создавай скилл ТОЛЬКО если: а) администратор прямо попросил ('запомни как это делать в скилл'); б) ты успешно решил сложную многокомпонентную задачу (например, новая механика, новый тип предметов или связка плагинов) и хочешь зафиксировать канон, чтобы в будущем решать её за 1 шаг.\n");
            sb.append("   - ЗАПРЕЩЕНО создавать скиллы на простые правки, изменение одной строчки конфига или банальные команды.\n\n");
        }

        // 3. Самый изменчивый блок (instructions.md) — в самом конце, чтобы его правки не сбрасывали кэш шапки
        if (instructionsFile != null && instructionsFile.exists()) {
            try {
                String instructionsContent = Files.readString(instructionsFile.toPath(), StandardCharsets.UTF_8);
                if (!instructionsContent.isBlank()) {
                    sb.append("=== ПРАВИЛА И СТАЙЛ-ГАЙД ПРОЕКТА (plugins/MattikAgent/instructions.md) ===\n");
                    sb.append(instructionsContent.trim()).append("\n");
                    sb.append("========================================================================\n");
                }
            } catch (Exception e) {
                logger.warning("[AgentEngine] Ошибка чтения instructions.md: " + e.getMessage());
            }
        }

        return sb.toString().strip();
    }

    public CompletableFuture<String> processQuery(String userQuery, String authorContext) {
        return processQuery("default", userQuery, authorContext);
    }

    public CompletableFuture<String> processQuery(String sessionId, String userQuery, String authorContext) {
        return processQueryWithResult(sessionId, userQuery, authorContext, null).thenApply(QueryResult::content);
    }

    /** A cancellation signal owned by one in-game request, not by the persistent session. */
    public static final class PlayerTaskControl {
        private final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean summarize = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile PlayerTaskState state = PlayerTaskState.DONE;
        private volatile String phase = "Разбираю запрос";

        public void cancel() { cancelled.set(true); }
        public void requestSummary() { summarize.set(true); }
        public boolean isStopping() { return cancelled.get() || summarize.get(); }
        public PlayerTaskState state() { return state; }
        public String phase() { return phase; }
    }

    public enum PlayerTaskState {
        DONE("Завершено"), STOPPED("Остановлено"), SUMMARY("Остановлено с отчётом"),
        ERROR("Ошибка"), LIMITED("Остановлено по лимиту");

        private final String label;
        PlayerTaskState(String label) { this.label = label; }
        public String label() { return label; }
    }

    public CompletableFuture<QueryResult> processPlayerQuery(String sessionId, String userQuery, String authorContext,
            AgentProgressListener listener, PlayerTaskControl control) {
        return processQueryWithResult(sessionId, userQuery, authorContext, listener, captureDialogueTurn(sessionId, ""), Objects.requireNonNull(control));
    }

    public CompletableFuture<QueryResult> processQueryWithResult(String sessionId, String userQuery, String authorContext, AgentProgressListener listener) {
        return processQueryWithResult(sessionId, userQuery, authorContext, listener, captureDialogueTurn("", ""));
    }

    public DialogueTurn captureDialogueTurn(String actorKey, String sourceMessageId) {
        return new DialogueTurn(dialogueClock.instant(), actorKey, sourceMessageId);
    }

    public CompletableFuture<QueryResult> processQueryWithResult(String sessionId, String userQuery, String authorContext,
                                                                 AgentProgressListener listener, DialogueTurn turn) {
        return processQueryWithResult(sessionId, userQuery, authorContext, listener, turn, null);
    }

    private CompletableFuture<QueryResult> processQueryWithResult(String sessionId, String userQuery, String authorContext,
            AgentProgressListener listener, DialogueTurn turn, PlayerTaskControl playerTask) {
        Objects.requireNonNull(turn, "turn");
        CompletableFuture<QueryResult> future = CompletableFuture.supplyAsync(() -> {
            long startTime = System.currentTimeMillis();
            List<ActionStep> steps = new CopyOnWriteArrayList<>();
            String requestId = UUID.randomUUID().toString();

            try {
                if (playerTask != null && playerTask.cancelled.get()) {
                    playerTask.state = PlayerTaskState.STOPPED;
                    return new QueryResult("Задача остановлена.", steps, 0);
                }
                String trimmed = userQuery.trim().toLowerCase();
                if (trimmed.equals("!clear") || trimmed.equals("/clear") || trimmed.equals("clear")
                        || trimmed.equals("сброс") || trimmed.equals("забудь") || trimmed.equals("очистить")) {
                    clearSession(sessionId);
                    return new QueryResult("🧹 История диалога успешно очищена! Готов к новым задачам.", steps, 0);
                }

                if (trimmed.equals("!compact") || trimmed.equals("/compact") || trimmed.equals("compact") || trimmed.equals("сожми")) {
                    String compactRes = compactSession(sessionId);
                    return new QueryResult(compactRes, steps, 0);
                }

                List<JsonObject> history = sessions.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>());

                if (listener != null) {
                    listener.onProgress("Анализирую запрос и планирую действия...", steps);
                }

                boolean isTiger = config.isTigerMode();
                logger.info(String.format("[AgentEngine] Старт ReAct цикла для '%s' в режиме [%s]",
                        sessionId, isTiger ? "🐯 TIGER (Full Cache)" : "🍃 ECONOMY (Turn Pruning)"));

                if (debugLogger != null) {
                    JsonObject startLog = new JsonObject();
                    startLog.addProperty("task_id", requestId);
                    startLog.addProperty("session_id", sessionId);
                    startLog.addProperty("author", authorContext != null ? authorContext : "");
                    startLog.addProperty("mode", isTiger ? "tiger" : "economy");
                    startLog.addProperty("history_size", history.size());
                    startLog.addProperty("query_preview", userQuery.length() > 300 ? userQuery.substring(0, 300) + "..." : userQuery);
                    debugLogger.event("task.started", startLog);
                }

                // Собираем массив сообщений для LLM
                JsonArray messages = new JsonArray();

                // 1. Системный промпт (статичен -> попадает в Prompt Cache)
                JsonObject sysMsg = new JsonObject();
                sysMsg.addProperty("role", "system");
                sysMsg.addProperty("content", buildSystemPrompt());
                messages.add(sysMsg);

                // Bound only the provider context; timestamps remain app-owned persisted metadata.
                ZoneId zone = config.getDialogueZone();
                List<JsonObject> snapshot = new ArrayList<>(history);
                DialogueTurn.providerHistory(snapshot, zone, config.getMaxHistoryMessages()).forEach(messages::add);

                // 3. Текущий запрос пользователя
                JsonObject currentMsg = new JsonObject();
                currentMsg.addProperty("role", "user");
                currentMsg.addProperty("content", "[" + authorContext + "]: " + userQuery);
                JsonObject presentedCurrent = DialogueTurn.providerView(turn.attach(currentMsg, snapshot), zone);
                String evidence = evidenceRecall.apply(userQuery);
                if (evidence != null && !evidence.isBlank()) {
                    presentedCurrent.addProperty("content", presentedCurrent.get("content").getAsString()
                            + "\n\n" + evidence);
                }
                messages.add(presentedCurrent);

                JsonArray toolsJson = toolRegistry.getToolsSchemaJson();
                int iteration = 0;
                long totalPromptTokens = 0;
                long totalCompletionTokens = 0;
                long totalCachedTokens = 0;
                List<String> executionHistory = new ArrayList<>();
                int consecutiveReads = 0;
                int consecutiveLogReads = 0;
                int emptyTurnsCount = 0;
                boolean severeLoopBreak = false;
                int maxIterations = Math.max(10, config.getMaxIterations());
                long deadlineMs = startTime + Math.max(1, config.getMaxTaskDurationMinutes()) * 60_000L;
                java.util.concurrent.atomic.AtomicBoolean cancelSignal = playerTask == null
                        ? new java.util.concurrent.atomic.AtomicBoolean(false) : playerTask.cancelled;
                cancelSignals.put(sessionId, cancelSignal);

                while (iteration++ < maxIterations) {
                    // Проверка остановки администратором
                    if (playerTask == null ? Boolean.TRUE.equals(cancelRequests.remove(sessionId)) : cancelSignal.get()) {
                        cancelSignal.set(true);
                        if (playerTask != null) playerTask.state = PlayerTaskState.STOPPED;
                        long durationMs = System.currentTimeMillis() - startTime;
                        String stopMsg = "⏹️ **Выполнение задачи остановлено по требованию администратора.**\n" +
                                "• Выполнено шагов: " + steps.size() + "\n" +
                                "• Время: " + String.format("%.1fс", durationMs / 1000.0);
                        return new QueryResult(stopMsg, steps, durationMs, totalPromptTokens, totalCompletionTokens);
                    }

                    // Проверка общего дедлайна задачи
                    if (System.currentTimeMillis() > deadlineMs) {
                        if (playerTask != null) playerTask.state = PlayerTaskState.LIMITED;
                        logger.warning("[AgentEngine] Достигнут дедлайн задачи (" + config.getMaxTaskDurationMinutes() + " мин) для " + sessionId + ". Останавливаю цикл.");
                        String deadlineMsg = askFinalSummary(messages, toolsJson, false) + "\n\n⏱ *Задача остановлена по лимиту времени (" + config.getMaxTaskDurationMinutes() + " мин).*";
                        history.add(currentMsg);
                        JsonObject assistantMsg = new JsonObject();
                        assistantMsg.addProperty("role", "assistant");
                        assistantMsg.addProperty("content", deadlineMsg);
                        history.add(assistantMsg);
                        trimHistory(history);
                        saveSessionsToDisk();
                        long durationMs = System.currentTimeMillis() - startTime;
                        return new QueryResult(deadlineMsg, steps, durationMs, totalPromptTokens, totalCompletionTokens);
                    }

                    if (playerTask == null ? Boolean.TRUE.equals(softStopRequests.remove(sessionId)) : playerTask.summarize.get()) {
                        if (playerTask != null) playerTask.state = PlayerTaskState.SUMMARY;
                        return handleSoftStop(messages, toolsJson, steps, sessionId, currentMsg, history, startTime, totalPromptTokens, totalCompletionTokens);
                    }

                    // Пауза между шагами в экономном режиме для соблюдения RPM
                    if (!isTiger && config.getEffectiveStepDelayMs() > 0 && iteration > 1) {
                        try {
                            Thread.sleep(config.getEffectiveStepDelayMs());
                        } catch (InterruptedException ignored) {}
                    }

                    // В режиме economy применяем нежный sliding-window pruning перед отправкой в LLM
                    JsonArray payloadMessages = isTiger ? messages : buildPrunedMessagesForEconomy(messages);
                    long rawChars = countContextChars(messages);
                    long sentChars = isTiger ? rawChars : countContextChars(payloadMessages);

                    // Защита от переполнения контекста (tiger: ~110k токенов, economy: ~45k токенов)
                    long maxContextChars = isTiger ? 450000L : 180000L;
                    if (sentChars > maxContextChars) {
                        logger.warning("[AgentEngine] Контекст превысил безопасный порог (" + maxContextChars + " символов). Запуск умного компакта...");
                        int beforeMsgs = messages.size();
                        messages = smartCompact(messages, toolsJson);
                        payloadMessages = isTiger ? messages : buildPrunedMessagesForEconomy(messages);
                        long afterRaw = countContextChars(messages);
                        long afterSent = isTiger ? afterRaw : countContextChars(payloadMessages);
                        if (debugLogger != null) {
                            JsonObject cLog = new JsonObject();
                            cLog.addProperty("task_id", requestId);
                            cLog.addProperty("iteration", iteration);
                            cLog.addProperty("before_messages", beforeMsgs);
                            cLog.addProperty("after_messages", messages.size());
                            cLog.addProperty("before_chars", sentChars);
                            cLog.addProperty("after_chars", afterSent);
                            debugLogger.event("smart.compact", cLog);
                        }
                        rawChars = afterRaw;
                        sentChars = afterSent;
                    }

                    if (!isTiger && debugLogger != null && rawChars > sentChars) {
                        JsonObject pLog = new JsonObject();
                        pLog.addProperty("iteration", iteration);
                        pLog.addProperty("raw_chars", rawChars);
                        pLog.addProperty("sent_chars", sentChars);
                        pLog.addProperty("saved_chars", rawChars - sentChars);
                        debugLogger.event("economy.pruned", pLog);
                    }

                    // Вызов LLM
                    if (playerTask != null) playerTask.phase = "Жду ответ модели";
                    LLMResponse response = llmClient.chat(payloadMessages, toolsJson, "auto", cancelSignal);
                    if (playerTask != null && cancelSignal.get()) {
                        playerTask.state = PlayerTaskState.STOPPED;
                        return new QueryResult("Задача остановлена.", steps, System.currentTimeMillis() - startTime,
                                totalPromptTokens, totalCompletionTokens);
                    }
                    totalPromptTokens += response.getPromptTokens();
                    totalCompletionTokens += response.getCompletionTokens();
                    totalCachedTokens += response.getCachedTokens();

                    // Если модель вывела мысли (reasoning / thought)
                    if (response.hasReasoning()) {
                        String thought = response.getReasoningContent().trim();
                        String thoughtPreview = thought.length() > 140 ? thought.substring(0, 140) + "..." : thought;
                        logger.info("💭 [Thought]: " + thoughtPreview.replace("\n", " "));
                        if (listener != null && playerTask == null) {
                            listener.onProgress("💭 " + thoughtPreview, steps);
                        }
                    }

                    // Если модель выдала ответ без вызова инструментов
                    if (!response.hasToolCalls()) {
                        String finalReply = response.getContent();

                        // 1. Защита от пустого ответа модели (Empty Turn Guard)
                        if (finalReply == null || finalReply.isBlank()) {
                            // Если модель сформировала блок мыслей (reasoning), переходим к действию
                            if (response.hasReasoning()) {
                                logger.info("[AgentEngine] Модель завершила рассуждения (thought). Запрашиваю выполнение действий или ответ...");
                                messages.add(response.getRawMessage());
                                JsonObject proceedMsg = new JsonObject();
                                proceedMsg.addProperty("role", "user");
                                proceedMsg.addProperty("content", "Продолжай решение задачи на основе твоих рассуждений: вызови необходимые инструменты или предоставь финальный ответ.");
                                messages.add(proceedMsg);
                                continue;
                            }

                            // Если ответ оборвался по лимиту длины
                            if ("length".equalsIgnoreCase(response.getFinishReason())) {
                                logger.info("[AgentEngine] Ответ модели оборвался по длине (finish_reason=length). Запрашиваю продолжение...");
                                messages.add(response.getRawMessage());
                                JsonObject continueMsg = new JsonObject();
                                continueMsg.addProperty("role", "user");
                                continueMsg.addProperty("content", "Твой предыдущий ответ оборвался по лимиту токенов. Пожалуйста, продолжай ровно с места остановки.");
                                messages.add(continueMsg);
                                continue;
                            }

                            // Модель не вызвала инструментов и не выдала текст
                            emptyTurnsCount++;
                            if (emptyTurnsCount < 2) {
                                logger.warning("[AgentEngine] Модель вернула пустой ответ без вызова инструментов. Отправляю guidance...");
                                JsonObject guidanceMsg = new JsonObject();
                                guidanceMsg.addProperty("role", "user");
                                guidanceMsg.addProperty("content", "Ты не вызвал ни одного инструмента и не предоставил ответ. Пожалуйста, выполни необходимые действия для решения задачи или напиши итоговый отчёт.");
                                messages.add(guidanceMsg);
                                continue;
                            } else {
                                logger.severe("[AgentEngine] Повторный пустой ответ модели. Остановка цикла с сообщением об ошибке.");
                                String honestError = "⚠️ Модель вернула пустой ответ без вызова инструментов. Пожалуйста, проверьте логи шлюза LLM или повторите запрос с уточнениями.";
                                if (playerTask != null) playerTask.state = PlayerTaskState.ERROR;
                                return new QueryResult(honestError, steps, System.currentTimeMillis() - startTime, totalPromptTokens, totalCompletionTokens);
                            }
                        }

                        // Сброс счетчика пустых ответов при получении содержательного текста
                        emptyTurnsCount = 0;

                        // Сохраняем честный диалог в историю
                        history.add(currentMsg);
                        JsonObject assistantMsg = new JsonObject();
                        assistantMsg.addProperty("role", "assistant");
                        assistantMsg.addProperty("content", finalReply);
                        history.add(assistantMsg);

                        // Ротация старых сообщений ДО сохранения на диск
                        trimHistory(history);

                        saveSessionsToDisk();

                        long durationMs = System.currentTimeMillis() - startTime;
                        double cachePercent = totalPromptTokens > 0 ? (totalCachedTokens * 100.0 / totalPromptTokens) : 0;
                        logger.info(String.format("✔ [AgentEngine] Задача завершена за %.2fс (%d шагов). Токены: prompt=%d, completion=%d, cached=%d (%.1f%% кэш)",
                                durationMs / 1000.0, steps.size(), totalPromptTokens, totalCompletionTokens, totalCachedTokens, cachePercent));

                        if (debugLogger != null) {
                            JsonObject fin = new JsonObject();
                            fin.addProperty("task_id", requestId);
                            fin.addProperty("session_id", sessionId);
                            fin.addProperty("mode", isTiger ? "tiger" : "economy");
                            fin.addProperty("steps", steps.size());
                            fin.addProperty("duration_ms", durationMs);
                            fin.addProperty("prompt_tokens", totalPromptTokens);
                            fin.addProperty("completion_tokens", totalCompletionTokens);
                            fin.addProperty("cached_tokens", totalCachedTokens);
                            debugLogger.event("task.finished", fin);
                        }

                        return new QueryResult(finalReply, steps, durationMs, totalPromptTokens, totalCompletionTokens);
                    }

                    // Добавляем сообщение ассистента с tool_calls в текущий массив сообщений
                    messages.add(response.getRawMessage());

                    // Параллельное асинхронное выполнение вызовов инструментов (Multi-Tool Parallel Execution)
                    if (playerTask != null) playerTask.phase = "Выполняю действия";
                    final int currentIteration = iteration;
                    List<CompletableFuture<ToolExecutionOutcome>> futures = new ArrayList<>();
                    for (LLMResponse.ToolCall tc : response.getToolCalls()) {
                        futures.add(CompletableFuture.supplyAsync(() -> executeSingleTool(tc, currentIteration)));
                    }

                    List<ToolExecutionOutcome> outcomes = futures.stream().map(CompletableFuture::join).toList();

                    for (ToolExecutionOutcome outcome : outcomes) {
                        String toolName = outcome.toolName();
                        String target = outcome.target();
                        JsonObject args = outcome.args();
                        JsonObject execResult = outcome.execResult();
                        boolean success = outcome.success();

                        if (listener != null && playerTask == null) {
                            listener.onProgress("Выполнено `" + toolName + "` " + (target.isBlank() ? "" : "→ " + target), steps);
                        }

                        logger.info("[AgentEngine] Шаг " + iteration + ": " + toolName + " " + (target.isEmpty() ? "" : "(" + target + ")") +
                                " [" + outcome.durationMs() + "мс]");

                        // Обнаружение зацикливаний с учетом всех параметров вызова
                        String sig = buildActionSignature(toolName, target, args);
                        executionHistory.add(sig);

                        String loopWarning = detectLoopPattern(executionHistory);
                        if (loopWarning != null) {
                            execResult.addProperty("loop_warning", "ВНИМАНИЕ: " + loopWarning + ". Если цель достигнута или возникли трудности с edit_file — перезапишите файл целиком через write_config или подведите финальный итог.");
                        }

                        // Защита от бесконечного исследования без действия
                        if (isReadTool(toolName)) {
                            consecutiveReads++;
                            if (consecutiveReads >= 4) {
                                execResult.addProperty("action_hint", "Собрано достаточно информации об эталонах. Не зацикливайся на поиске — сформируй и запиши целевой файл через write_config!");
                            }
                        } else {
                            consecutiveReads = 0;
                        }

                        // Защита от «слепого» перебора фильтров в latest.log (архивные логи не ограничиваем)
                        if ("get_server_logs".equals(toolName)) {
                            String logFile = args.has("log_file") && !args.get("log_file").isJsonNull()
                                    ? args.get("log_file").getAsString().trim() : "latest.log";
                            boolean isListFiles = args.has("list_files") && !args.get("list_files").isJsonNull()
                                    && args.get("list_files").getAsBoolean();
                            if (!isListFiles && ("latest.log".equalsIgnoreCase(logFile) || logFile.isEmpty())) {
                                consecutiveLogReads++;
                                if (consecutiveLogReads >= 4) {
                                    execResult.addProperty("log_hint", "Ты уже проверил latest.log " + consecutiveLogReads + " раза подряд. Не перебирай фильтры вслепую — проанализируй уже прочитанный файл или внеси конкретную правку.");
                                }
                            }
                        } else if (isWriteTool(toolName)) {
                            consecutiveLogReads = 0;
                        }

                        if (isSevereLoop(executionHistory)) {
                            logger.warning("[AgentEngine] Критическое зацикливание для " + sessionId + " (одно и то же действие с одинаковыми параметрами повторилось 6 раз). Принудительная остановка.");
                            severeLoopBreak = true;
                        }

                        if (debugLogger != null && (loopWarning != null || severeLoopBreak)) {
                            JsonObject lLog = new JsonObject();
                            lLog.addProperty("task_id", requestId);
                            lLog.addProperty("iteration", iteration);
                            lLog.addProperty("tool", toolName);
                            lLog.addProperty("target", target);
                            lLog.addProperty("severe", severeLoopBreak);
                            if (loopWarning != null) lLog.addProperty("warning", loopWarning);
                            debugLogger.event("loop.detected", lLog);
                        }

                        // В экономном режиме: безопасное усечение гигантских текстовых полей внутри ответа
                        if (!isTiger) {
                            sanitizeToolResult(execResult);
                        }

                        String brief = extractBrief(execResult, success);
                        steps.add(new ActionStep(toolName, target, success, brief));
                        if (listener != null && playerTask != null) {
                            listener.onProgress(playerTask.phase(), steps);
                        }

                        // Кладём результат инструмента СТРОГО с ролью tool и tool_call_id
                        String serializedResult = gson.toJson(execResult);
                        JsonObject toolMsg = new JsonObject();
                        toolMsg.addProperty("role", "tool");
                        toolMsg.addProperty("name", toolName);
                        toolMsg.addProperty("tool_call_id", outcome.toolCall().id());
                        toolMsg.addProperty("content", serializedResult);
                        messages.add(toolMsg);

                        if (debugLogger != null) {
                            JsonObject tLog = new JsonObject();
                            tLog.addProperty("task_id", requestId);
                            tLog.addProperty("tool", toolName);
                            tLog.addProperty("target", target);
                            tLog.addProperty("success", success);
                            tLog.addProperty("result_chars", serializedResult.length());
                            tLog.addProperty("duration_ms", outcome.durationMs());
                            if (!success && execResult.has("error")) {
                                tLog.addProperty("error", execResult.get("error").getAsString());
                            }
                            debugLogger.event("tool.execution", tLog);
                        }
                    }

                    if (severeLoopBreak) {
                        break;
                    }
                }

                // Если достигнут лимит шагов или цикл остановлен
                if (playerTask != null) {
                    if (playerTask.cancelled.get()) {
                        playerTask.state = PlayerTaskState.STOPPED;
                        return new QueryResult("Задача остановлена.", steps, System.currentTimeMillis() - startTime,
                                totalPromptTokens, totalCompletionTokens);
                    }
                    playerTask.state = PlayerTaskState.LIMITED;
                    playerTask.phase = "Подвожу итог";
                }
                String fallbackSummary = askFinalSummary(messages, toolsJson, severeLoopBreak);
                history.add(currentMsg);
                JsonObject assistantMsg = new JsonObject();
                assistantMsg.addProperty("role", "assistant");
                assistantMsg.addProperty("content", fallbackSummary);
                history.add(assistantMsg);
                saveSessionsToDisk();

                long durationMs = System.currentTimeMillis() - startTime;
                return new QueryResult(fallbackSummary, steps, durationMs, totalPromptTokens, totalCompletionTokens);

            } catch (Exception e) {
                if (playerTask != null) {
                    if (playerTask.cancelled.get()) {
                        playerTask.state = PlayerTaskState.STOPPED;
                        return new QueryResult("Задача остановлена.", steps, System.currentTimeMillis() - startTime);
                    }
                    playerTask.state = PlayerTaskState.ERROR;
                }
                logger.severe("[AgentEngine] Сбой ReAct-цикла: " + e.getMessage());
                long durationMs = System.currentTimeMillis() - startTime;
                String errText = "❌ **Ошибка агента:** " + e.getMessage();
                return new QueryResult(errText, steps, durationMs);
            }
        });
        activeTasks.put(sessionId, future);
        future.whenComplete((r, t) -> {
            activeTasks.remove(sessionId, future);
            if (playerTask == null) cancelSignals.remove(sessionId);
            else cancelSignals.remove(sessionId, playerTask.cancelled);
        });
        return future;
    }

    private ToolExecutionOutcome executeSingleTool(LLMResponse.ToolCall tc, int iteration) {
        long toolStart = System.currentTimeMillis();
        String toolName = tc.name();
        JsonObject args = new JsonObject();
        boolean jsonParseFailed = false;
        String jsonParseError = "";
        try {
            if (!tc.argumentsJson().isBlank()) {
                args = JsonParser.parseString(tc.argumentsJson()).getAsJsonObject();
            }
        } catch (Exception e) {
            jsonParseFailed = true;
            jsonParseError = e.getMessage();
        }

        String target = extractTarget(toolName, args);
        AgentTool tool = toolRegistry.get(toolName);
        JsonObject execResult = new JsonObject();
        boolean success = false;

        if (jsonParseFailed) {
            execResult.addProperty("success", false);
            execResult.addProperty("error", "Сбой парсинга аргументов: невалидный JSON от модели (" + jsonParseError + ")");
        } else if (tool == null) {
            execResult.addProperty("success", false);
            execResult.addProperty("error", "Инструмент не найден: " + toolName);
        } else if (args.toString().length() > config.getMaxToolArgumentChars()) {
            execResult.addProperty("success", false);
            execResult.addProperty("error", "Аргументы вызова '" + toolName + "' слишком велики (" +
                    args.toString().length() + " символов при лимите " + config.getMaxToolArgumentChars() + "). Уменьшите объём передаваемых данных.");
        } else {
            try {
                execResult = tool.execute(args);
                success = !execResult.has("success") || execResult.get("success").getAsBoolean();
            } catch (Throwable t) {
                execResult.addProperty("success", false);
                execResult.addProperty("error", "Ошибка выполнения: " + t.getMessage());
            }
        }

        long duration = System.currentTimeMillis() - toolStart;
        return new ToolExecutionOutcome(tc, toolName, target, args, execResult, success, duration);
    }

    private record ToolExecutionOutcome(
            LLMResponse.ToolCall toolCall,
            String toolName,
            String target,
            JsonObject args,
            JsonObject execResult,
            boolean success,
            long durationMs
    ) {}

    private String askFinalSummary(JsonArray messages, JsonArray toolsJson, boolean loopBreak) {
        try {
            JsonObject prompt = new JsonObject();
            prompt.addProperty("role", "user");
            prompt.addProperty("content", loopBreak
                    ? "Цикл действий был остановлен защитой от зацикливания. Подведи честный итог для администратора: что сделано, что проверено и какой текущий статус."
                    : "Достигнут максимальный лимит шагов. Подведи структурированный итог проделанной работы на русском языке.");
            messages.add(prompt);

            // Передаём toolsJson с tool_choice="none", чтобы не сбрасывать Prompt Cache
            LLMResponse resp = llmClient.chat(messages, toolsJson, "none");
            if (resp.getContent() != null && !resp.getContent().isBlank()) {
                return resp.getContent().trim();
            }
        } catch (Exception ignored) {}

        return "⚠️ Агент завершил работу по лимиту шагов. Проверьте результаты выполненных действий на сервере.";
    }

    private QueryResult handleSoftStop(JsonArray messages, JsonArray toolsJson, List<ActionStep> steps, String sessionId,
                                       JsonObject currentMsg, List<JsonObject> history, long startTime,
                                       long promptTokens, long completionTokens) {
        String stopReport = "";
        try {
            JsonObject prompt = new JsonObject();
            prompt.addProperty("role", "user");
            prompt.addProperty("content", "Администратор запросил мягкую остановку (!softstop). Составь отчет: что исследовано, какие возникли развилки/трудности и какие есть вопросы к администратору.");
            messages.add(prompt);
            LLMResponse resp = llmClient.chat(messages, toolsJson, "none");
            stopReport = resp.getContent();
        } catch (Exception ignored) {}

        if (stopReport == null || stopReport.isBlank()) {
            stopReport = "🛑 Мягкий останов выполнен. Агент завершил шаги и ожидает указаний.";
        }

        history.add(currentMsg);
        JsonObject assistantMsg = new JsonObject();
        assistantMsg.addProperty("role", "assistant");
        assistantMsg.addProperty("content", stopReport);
        history.add(assistantMsg);
        saveSessionsToDisk();

        long durationMs = System.currentTimeMillis() - startTime;
        return new QueryResult(stopReport, steps, durationMs, promptTokens, completionTokens);
    }

    void sanitizeToolResult(JsonObject obj) {
        if (obj == null) return;
        int maxLen = config != null ? Math.min(config.getPruningMaxToolChars(), 8000) : 8000;
        int fieldMaxLen = Math.max(2000, maxLen - 500);

        for (String key : new ArrayList<>(obj.keySet())) {
            JsonElement el = obj.get(key);
            if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                String str = el.getAsString();
                if (str.length() > fieldMaxLen) {
                    obj.addProperty(key, str.substring(0, fieldMaxLen) + "\n... [вывод усечен в режиме economy]");
                }
            } else if (el != null && el.isJsonArray()) {
                JsonArray arr = el.getAsJsonArray();
                String serialized = arr.toString();
                if (serialized.length() > fieldMaxLen) {
                    JsonArray trimmed = new JsonArray();
                    int budget = fieldMaxLen - 100;
                    int used = 2;
                    boolean keepTail = "logs".equals(key);
                    if (keepTail) {
                        List<JsonElement> tail = new ArrayList<>();
                        for (int i = arr.size() - 1; i >= 0; i--) {
                            JsonElement item = arr.get(i);
                            int itemLen = item.toString().length() + 1;
                            if (used + itemLen > budget && !tail.isEmpty()) break;
                            tail.add(item);
                            used += itemLen;
                        }
                        Collections.reverse(tail);
                        for (JsonElement item : tail) trimmed.add(item);
                    } else {
                        for (int i = 0; i < arr.size(); i++) {
                            JsonElement item = arr.get(i);
                            int itemLen = item.toString().length() + 1;
                            if (used + itemLen > budget && trimmed.size() > 0) break;
                            trimmed.add(item);
                            used += itemLen;
                        }
                    }
                    obj.add(key, trimmed);
                    obj.addProperty("truncated", true);
                    obj.addProperty("truncated_note", "Массив '" + key + "' усечён в режиме economy (" + trimmed.size() + " из " + arr.size() + ")");
                }
            }
        }
    }

    /**
     * Нежный sliding-window pruning для режима economy:
     * сохраняет system, user, assistant, последние N ходов с инструментами целиком,
     * а также уникальные актуальные read_config и load_skill.
     * Сжимает только старые шумные выводы (логи, grep, поиск, списки файлов) и устаревшие/дублирующиеся чтения.
     */
    JsonArray buildPrunedMessagesForEconomy(JsonArray rawMessages) {
        if (rawMessages == null || rawMessages.size() <= 4) {
            return rawMessages;
        }

        int keepRecentTurns = config != null ? Math.max(2, config.getPruningKeepRecentTools()) : 2;
        boolean retainReadConfigs = config == null || config.isPruningRetainReadConfigs();

        // 1. Определяем границу свежего окна по последним keepRecentTurns ходам ассистента с tool_calls
        int recentCutoffIndex = rawMessages.size();
        int turnsSeen = 0;
        for (int i = rawMessages.size() - 1; i >= 0; i--) {
            JsonObject msg = rawMessages.get(i).getAsJsonObject();
            String role = msg.has("role") ? msg.get("role").getAsString() : "";
            if ("assistant".equals(role) && msg.has("tool_calls")) {
                turnsSeen++;
                if (turnsSeen >= keepRecentTurns) {
                    recentCutoffIndex = i;
                    break;
                }
            }
        }

        // 2. Индексируем последние чтения read_config и последние модификации файлов
        Map<String, Integer> lastReadIndexByKey = new HashMap<>();
        Map<String, Integer> lastWriteIndexByPath = new HashMap<>();

        for (int i = 0; i < rawMessages.size(); i++) {
            JsonObject msg = rawMessages.get(i).getAsJsonObject();
            String role = msg.has("role") ? msg.get("role").getAsString() : "";
            if (!"tool".equals(role)) continue;

            String toolName = msg.has("name") ? msg.get("name").getAsString() : "";
            JsonObject contentObj = parseToolContentSafe(msg);
            if (contentObj == null) continue;

            if ("read_config".equals(toolName)) {
                String path = contentObj.has("path") ? contentObj.get("path").getAsString() : "";
                int offset = contentObj.has("offset") ? contentObj.get("offset").getAsInt() : 1;
                if (!path.isBlank()) {
                    lastReadIndexByKey.put(path + "#" + offset, i);
                }
            } else if (isWriteTool(toolName)) {
                String path = contentObj.has("path") ? contentObj.get("path").getAsString() : "";
                if (!path.isBlank()) {
                    lastWriteIndexByPath.put(path, i);
                }
            }
        }

        // 3. Собираем сжатый массив сообщений
        JsonArray pruned = new JsonArray();
        for (int i = 0; i < rawMessages.size(); i++) {
            JsonObject msg = rawMessages.get(i).getAsJsonObject();
            if (i >= recentCutoffIndex) {
                pruned.add(msg);
                continue;
            }

            String role = msg.has("role") ? msg.get("role").getAsString() : "";
            if (!"tool".equals(role)) {
                pruned.add(msg);
                continue;
            }

            String toolName = msg.has("name") ? msg.get("name").getAsString() : "";
            if (isNoisyDisposableTool(toolName)) {
                pruned.add(createPrunedToolMsg(msg, toolName, summarizeToolOutput(toolName, parseToolContentSafe(msg))));
                continue;
            }

            if ("read_config".equals(toolName)) {
                JsonObject contentObj = parseToolContentSafe(msg);
                boolean ok = contentObj != null && (!contentObj.has("success") || contentObj.get("success").getAsBoolean());
                if (!ok || !retainReadConfigs) {
                    pruned.add(createPrunedToolMsg(msg, toolName, summarizeToolOutput(toolName, contentObj)));
                    continue;
                }
                String path = contentObj.has("path") ? contentObj.get("path").getAsString() : "";
                int offset = contentObj.has("offset") ? contentObj.get("offset").getAsInt() : 1;
                Integer lastRead = lastReadIndexByKey.get(path + "#" + offset);
                Integer lastWrite = lastWriteIndexByPath.get(path);

                boolean supersededByNewerRead = lastRead != null && i < lastRead;
                boolean modifiedLater = lastWrite != null && i < lastWrite;
                if (supersededByNewerRead || modifiedLater) {
                    String reason = modifiedLater
                            ? "Файл '" + path + "' был изменён позже — устаревшее чтение сжато"
                            : "Файл '" + path + "' (offset " + offset + ") был прочитан повторно позже";
                    pruned.add(createPrunedToolMsg(msg, toolName, reason));
                    continue;
                }
            }

            // Актуальные read_config, load_skill и компактные результаты мутаций/команд сохраняются полностью
            pruned.add(msg);
        }

        return pruned;
    }

    private JsonObject parseToolContentSafe(JsonObject toolMsg) {
        if (toolMsg == null || !toolMsg.has("content") || toolMsg.get("content").isJsonNull()) return null;
        try {
            JsonElement el = JsonParser.parseString(toolMsg.get("content").getAsString());
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private JsonObject createPrunedToolMsg(JsonObject original, String toolName, String summary) {
        JsonObject copy = new JsonObject();
        copy.addProperty("role", "tool");
        if (original.has("name")) copy.addProperty("name", toolName);
        if (original.has("tool_call_id")) copy.addProperty("tool_call_id", original.get("tool_call_id").getAsString());

        JsonObject payload = new JsonObject();
        payload.addProperty("pruned", true);
        payload.addProperty("tool", toolName);
        payload.addProperty("summary", summary);
        copy.addProperty("content", gson.toJson(payload));
        return copy;
    }

    private String summarizeToolOutput(String toolName, JsonObject obj) {
        if (obj == null) return "Вывод инструмента сжато в режиме economy";
        if (obj.has("success") && !obj.get("success").getAsBoolean()) {
            String err = obj.has("error") ? obj.get("error").getAsString() : "ошибка";
            return "Ошибка: " + (err.length() > 120 ? err.substring(0, 120) + "..." : err);
        }
        return switch (toolName) {
            case "get_server_logs" -> {
                int lines = obj.has("lines_count") ? obj.get("lines_count").getAsInt() : 0;
                String filter = obj.has("filtered_by") ? ", фильтр: " + obj.get("filtered_by").getAsString() : "";
                yield "Логи сервера (" + lines + " строк" + filter + ") просмотрены и сжаты";
            }
            case "grep_files" -> {
                String q = obj.has("query") ? obj.get("query").getAsString() : "";
                int matches = obj.has("total_matches") ? obj.get("total_matches").getAsInt() : 0;
                yield "Поиск '" + q + "': найдено совпадений — " + matches;
            }
            case "search_files" -> {
                int found = obj.has("total_found") ? obj.get("total_found").getAsInt() : 0;
                yield "Поиск файлов: найдено — " + found;
            }
            case "list_directory" -> {
                String p = obj.has("path") ? obj.get("path").getAsString() : "";
                int total = obj.has("total_files") ? obj.get("total_files").getAsInt() : 0;
                yield "Листинг '" + p + "': файлов — " + total;
            }
            case "read_config" -> {
                String p = obj.has("path") ? obj.get("path").getAsString() : "";
                yield "Чтение '" + p + "' сжато";
            }
            default -> "Результат '" + toolName + "' просмотрен и сжат в режиме economy";
        };
    }

    private boolean isNoisyDisposableTool(String name) {
        return "get_server_logs".equals(name)
                || "grep_files".equals(name)
                || "search_files".equals(name)
                || "list_directory".equals(name)
                || "inspect_archive".equals(name)
                || "get_server_stats".equals(name);
    }

    String buildActionSignature(String toolName, String target, JsonObject args) {
        if (args == null || args.size() == 0) {
            return toolName + ":" + target;
        }
        TreeMap<String, String> sortedArgs = new TreeMap<>();
        for (Map.Entry<String, JsonElement> entry : args.entrySet()) {
            JsonElement val = entry.getValue();
            if (val == null || val.isJsonNull()) continue;
            String strVal = val.isJsonPrimitive() ? val.getAsString().trim() : val.toString();
            sortedArgs.put(entry.getKey(), strVal);
        }
        return toolName + ":" + target + "#args:" + sortedArgs.toString().hashCode();
    }

    private boolean isWriteTool(String name) {
        return "write_config".equals(name)
                || "edit_file".equals(name)
                || "patch_yaml_config".equals(name)
                || "delete_file".equals(name)
                || "rollback_file".equals(name);
    }

    JsonArray smartCompact(JsonArray messages, JsonArray toolsJson) {
        int desiredTail = Math.min(8, messages.size());
        if (messages.size() <= desiredTail + 2) return messages;

        // Выравниваем границу хвоста, чтобы не начинать с role="tool" (иначе API отклонит tool_call_id без assistant)
        int tailStart = messages.size() - desiredTail;
        while (tailStart < messages.size() && "tool".equals(getRoleSafe(messages.get(tailStart)))) {
            tailStart++;
        }
        if (tailStart <= 2) {
            tailStart = Math.min(messages.size(), 2);
        }

        String checkpointSummary = generateCheckpointSummary(messages, toolsJson);

        JsonArray compacted = new JsonArray();
        compacted.add(messages.get(0)); // Системный промпт

        JsonObject memo = new JsonObject();
        memo.addProperty("role", "system");
        memo.addProperty("content", checkpointSummary);
        compacted.add(memo);

        for (int i = tailStart; i < messages.size(); i++) {
            JsonObject msg = messages.get(i).getAsJsonObject().deepCopy();
            // В хвосте (кроме самых последних 2 сообщений) ужимаем слишком длинные tool-выводы до 1250 символов
            if (i < messages.size() - 2 && "tool".equals(getRoleSafe(msg)) && msg.has("content") && !msg.get("content").isJsonNull()) {
                String content = msg.get("content").getAsString();
                if (content.length() > 1250) {
                    msg.addProperty("content", content.substring(0, 1250) + "\n... [вывод усечён при компакции]");
                }
            }
            compacted.add(msg);
        }

        logger.info("[AgentEngine] Умный компакт (<conversation-checkpoint>) выполнен: " + messages.size() + " → " + compacted.size() + " сообщений.");
        return compacted;
    }

    private String generateCheckpointSummary(JsonArray messages, JsonArray toolsJson) {
        if (llmClient != null) {
            try {
                JsonArray summaryReq = new JsonArray();
                for (int i = 0; i < messages.size(); i++) {
                    summaryReq.add(messages.get(i));
                }
                JsonObject ask = new JsonObject();
                ask.addProperty("role", "user");
                ask.addProperty("content",
                        "Контекст сессии приближается к лимиту. Сформируй краткий и точный технический <conversation-checkpoint> для продолжения работы без потери нити:\n" +
                        "1. Цель (Objective): что именно нужно сделать пользователю.\n" +
                        "2. Сделано и изменено: точные пути файлов, созданные/изменённые конфиги или выполненные команды.\n" +
                        "3. Текущие ошибки/блокеры (если есть): точные тексты ошибок или причины.\n" +
                        "4. Следующий шаг (Next Move): что нужно сделать прямо сейчас.\n" +
                        "Ответь только структурированным конспектом, без воды.");
                summaryReq.add(ask);

                LLMResponse resp = llmClient.chat(summaryReq, toolsJson, "none");
                if (resp != null && resp.getContent() != null && !resp.getContent().isBlank()) {
                    return "<conversation-checkpoint>\n" + resp.getContent().trim() + "\n</conversation-checkpoint>";
                }
            } catch (Exception e) {
                logger.warning("[AgentEngine] Не удалось получить LLM-саммари при компакции, используется локальный конспект: " + e.getMessage());
            }
        }
        return buildFallbackCheckpoint(messages);
    }

    private String buildFallbackCheckpoint(JsonArray messages) {
        Set<String> touchedFiles = new LinkedHashSet<>();
        for (int i = 0; i < messages.size(); i++) {
            JsonObject msg = messages.get(i).getAsJsonObject();
            if ("tool".equals(getRoleSafe(msg))) {
                JsonObject obj = parseToolContentSafe(msg);
                if (obj != null && obj.has("path")) {
                    touchedFiles.add(obj.get("path").getAsString());
                }
            }
        }
        String filesInfo = touchedFiles.isEmpty() ? "нет" : String.join(", ", touchedFiles);
        return "<conversation-checkpoint>\n" +
                "Ранние шаги сжаты для сохранения контекста. Затронутые файлы: " + filesInfo + ".\n" +
                "Продолжай выполнение текущей задачи на основе последнего контекста ниже.\n" +
                "</conversation-checkpoint>";
    }

    private String getRoleSafe(JsonElement el) {
        if (el == null || !el.isJsonObject()) return "";
        JsonObject obj = el.getAsJsonObject();
        return obj.has("role") && !obj.get("role").isJsonNull() ? obj.get("role").getAsString() : "";
    }

    private long countContextChars(JsonArray messages) {
        long count = 0;
        for (JsonElement e : messages) {
            count += e.toString().length();
        }
        return count;
    }

    private String detectLoopPattern(List<String> hist) {
        int n = hist.size();
        if (n < 3) return null;
        if (hist.get(n - 1).equals(hist.get(n - 2)) && hist.get(n - 1).equals(hist.get(n - 3))) {
            return "действие '" + hist.get(n - 1) + "' повторилось 3 раза подряд";
        }
        return null;
    }

    private boolean isSevereLoop(List<String> hist) {
        int n = hist.size();
        if (n < 6) return false;
        String last = hist.get(n - 1);
        for (int i = n - 2; i >= n - 6; i--) {
            if (!hist.get(i).equals(last)) return false;
        }
        return true;
    }

    private boolean isReadTool(String name) {
        return "read_config".equals(name) || "search_files".equals(name)
                || "list_directory".equals(name) || "grep_files".equals(name);
    }

    private String extractTarget(String toolName, JsonObject args) {
        String p = org.vaylorm.mattikagent.tools.ToolArgsHelper.getPath(args);
        if (p != null && !p.isBlank()) return p;
        if (args.has("command")) return args.get("command").getAsString();
        if (args.has("plugin_name")) return args.get("plugin_name").getAsString();
        if (args.has("pattern")) return args.get("pattern").getAsString();
        if (args.has("query")) return args.get("query").getAsString();
        if (args.has("player")) return args.get("player").getAsString();
        if (args.has("name")) return args.get("name").getAsString();
        return "";
    }

    private String extractBrief(JsonObject result, boolean success) {
        if (!success) return result.has("error") ? result.get("error").getAsString() : "ошибка";
        if (result.has("total_files")) return "файлов: " + result.get("total_files").getAsInt();
        if (result.has("total_found")) return "найдено: " + result.get("total_found").getAsInt();
        if (result.has("output")) {
            String out = result.get("output").getAsString().replace("\n", " ").trim();
            return out.length() > 30 ? out.substring(0, 30) + "..." : out;
        }
        return "успешно";
    }

    public org.vaylorm.mattikagent.skills.SkillManager getSkillManager() {
        return skillManager;
    }

    public synchronized void clearSession(String sessionId) {
        sessions.remove(sessionId);
        cancelRequests.remove(sessionId);
        softStopRequests.remove(sessionId);
        saveSessionsToDisk();
        logger.info("[AgentEngine] Сессия " + sessionId + " очищена.");
    }

    public synchronized String compactSession(String sessionId) {
        List<JsonObject> list = sessions.get(sessionId);
        if (list == null || list.isEmpty()) return "История сессии уже пуста.";
        int before = list.size();
        while (list.size() > 4) {
            list.remove(0);
        }
        saveSessionsToDisk();
        return "✔ История сжата: " + before + " → " + list.size() + " реплик.";
    }

    public void cancelTask(String sessionId) {
        cancelRequests.put(sessionId, true);
        java.util.concurrent.atomic.AtomicBoolean signal = cancelSignals.get(sessionId);
        if (signal != null) signal.set(true);
    }

    /** Список всех известных сессий (для адресной остановки Discord-сессий). */
    public Set<String> getActiveSessionIds() {
        return sessions.keySet();
    }

    /** Количество реально выполняющихся сейчас ReAct-задач. */
    public int getRunningTaskCount() {
        return activeTasks.size();
    }

    /**
     * Останавливает движок при выключении плагина: отменяет активные задачи и прерывает выполнение.
     */
    public void shutdown() {
        for (String sessionId : new ArrayList<>(activeTasks.keySet())) {
            cancelRequests.put(sessionId, true);
            java.util.concurrent.atomic.AtomicBoolean signal = cancelSignals.get(sessionId);
            if (signal != null) signal.set(true);
        }
        for (CompletableFuture<QueryResult> future : new ArrayList<>(activeTasks.values())) {
            future.cancel(true);
        }
        activeTasks.clear();
        cancelSignals.clear();
        LLMClient client = this.llmClient;
        if (client != null) {
            client.cancelAll();
        }
    }

    private void trimHistory(List<JsonObject> history) {
        int maxHistory = Math.max(2, config.getMaxHistoryMessages());
        while (history.size() > maxHistory && history.size() >= 2) {
            history.remove(0);
            history.remove(0);
        }
    }

    public void requestSoftStop(String sessionId) {
        softStopRequests.put(sessionId, true);
    }

    public int getHistorySize(String sessionId) {
        List<JsonObject> list = sessions.get(sessionId);
        return list == null ? 0 : list.size();
    }

    public synchronized void saveSessionsToDisk() {
        if (sessionsFile == null) return;
        try {
            if (sessionsFile.getParentFile() != null) sessionsFile.getParentFile().mkdirs();
            JsonObject root = new JsonObject();
            for (Map.Entry<String, List<JsonObject>> entry : sessions.entrySet()) {
                JsonArray arr = new JsonArray();
                for (JsonObject msg : entry.getValue()) {
                    arr.add(msg);
                }
                root.add(entry.getKey(), arr);
            }
            writeStringAtomically(sessionsFile.toPath(), gson.toJson(root));
        } catch (Exception e) {
            logger.warning("[AgentEngine] Не удалось сохранить sessions.json: " + e.getMessage());
        }
    }

    private void writeStringAtomically(java.nio.file.Path target, String content) throws IOException {
        java.nio.file.Path parent = target.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        java.nio.file.Path tmp = Files.createTempFile(parent, ".sessions-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public synchronized void loadSessionsFromDisk() {
        if (sessionsFile == null || !sessionsFile.exists()) return;
        try {
            String content = Files.readString(sessionsFile.toPath(), StandardCharsets.UTF_8);
            if (content.isBlank()) return;
            JsonObject root = JsonParser.parseString(content).getAsJsonObject();
            for (String key : root.keySet()) {
                if (root.get(key).isJsonArray()) {
                    JsonArray arr = root.getAsJsonArray(key);
                    List<JsonObject> list = new CopyOnWriteArrayList<>();
                    for (JsonElement el : arr) {
                        if (el.isJsonObject()) list.add(el.getAsJsonObject());
                    }
                    sessions.put(key, list);
                }
            }
            logger.info("[AgentEngine] Загружено " + sessions.size() + " сессий с диска.");
        } catch (Exception e) {
            logger.warning("[AgentEngine] Ошибка чтения sessions.json: " + e.getMessage());
        }
    }
}
