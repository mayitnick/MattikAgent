# AGENTS.md

## Назначение проекта
**MattikAgent** — автономная агентная среда на базе LLM (ReAct-цикл) для администрирования Minecraft-сервера Mattik (Paper 1.21.1). Работает в двух режимах: как Paper-плагин с интеграцией Discord (через DiscordSRV или встроенный JDA) и внутриигровой командой `/agent`, а также как автономный консольный клиент (`StandaloneRunner`) с доступом к файлам и RCON.

## Соглашение о доверии и ответственности
MattikAgent **намеренно** даёт агенту полную свободу действий: `execute_command` выполняет любые консольные команды без allowlist и подтверждений, агент может менять файлы, перезагружать плагины и действовать над игроками, а `discord.allow_all_channel_members: true` по умолчанию пускает к нему любого участника разрешённого канала. Это не баг, а осознанный дизайн ради «раскованного» агента.

**Устанавливая плагин, подключая свой LLM-шлюз и выдавая агенту доступ к серверу, вы полностью принимаете на себя ответственность за все его действия, включая галлюцинации модели и ошибочные команды.** Плагин не является защитным контуром; реальная защита — приватный Discord-канал, резервные копии и осторожность владельца. (Внутри плагина эта позиция обязательна и не должна «чиниться» случайными ограничениями.)

## Стек и окружение
- **Язык и сборка:** Java 21, Maven (`pom.xml`, обёртки `mvnw` / `mvnw.cmd`).
- **Платформа:** Paper API `1.21.1-R0.1-SNAPSHOT` (`provided`).
- **Интеграции и библиотеки:**
  - Discord: DiscordSRV `1.30.5` (`provided`, `softdepend`) и JDA `5.5.1` (shaded).
  - Сериализация и конфиги: Gson `2.11.0`, SnakeYAML `2.2` (shaded).
  - LLM-клиент: нативный `java.net.http.HttpClient` для OpenAI-совместимого API (`/chat/completions`, по умолчанию локальный Antigravity Manager `http://127.0.0.1:8045/v1`).
  - Тестирование: JUnit Jupiter `5.11.4`.

## Архитектура и карта файлов
```text
src/main/java/org/vaylorm/mattikagent/
├── MattikAgentPlugin.java          # Точка входа Paper-плагина (onEnable/onDisable, регистрация команд и 17 инструментов)
├── cli/StandaloneRunner.java       # Точка входа автономного CLI-раннера (Main-Class в shaded JAR)
├── agent/
│   ├── AgentEngine.java            # ReAct-ядро: циклы tool_calls, режимы tiger/economy, compact, sessions.json, instructions.md
│   ├── ActionStep.java             # Модель выполненного шага агента
│   ├── AgentProgressListener.java  # Callback прогресса выполнения шагов
│   └── QueryResult.java            # Итоговый результат запроса и статистика токенов
├── llm/
│   ├── LLMClient.java              # HTTP-клиент OpenAI-compatible API с ретраями (429/5xx) и парсингом cooldown
│   └── LLMResponse.java            # Модель ответа LLM (контент, reasoning, tool_calls, usage)
├── config/AgentConfig.java         # Независимый от Bukkit парсер config.yml через SnakeYAML
├── commands/AgentCommand.java      # Обработчик /agent (алиасы: ai, magent; право: mattikagent.admin)
├── discord/
│   ├── DiscordManager.java         # Выбор и запуск шлюза (DiscordSRVGateway или StandaloneJDAGateway)
│   ├── DiscordGateway.java         # Интерфейс шлюза Discord
│   ├── DiscordSRVGateway.java      # Шлюз поверх установленного плагина DiscordSRV
│   ├── StandaloneJDAGateway.java   # Автономный JDA-бот по токену из config.yml
│   └── DiscordMessageListener.java # Общая логика обработки сообщений и команд в Discord
├── security/
│   ├── SecurityManager.java        # Файловый sandbox: allowed_directories, forbidden_files, запрет Path Traversal и симлинков/junction
│   ├── DiscordAccessPolicy.java    # Единая политика доступа к запросам и системным командам Discord
│   └── BackupManager.java          # Создание и откат резервных копий с UUID в backups/agent/
├── tools/
│   ├── AgentTool.java              # Интерфейс инструмента агента (JSON Schema + execute)
│   ├── ToolRegistry.java           # Реестр инструментов и генерация схемы Function Calling
│   ├── ToolArgsHelper.java         # Безопасное извлечение аргументов из JsonObject
│   ├── ServerCommandDispatcher.java# Абстракция выполнения консольных команд (Bukkit или RCON)
│   ├── PaperMainThreadExecutor.java# Синхронизация задач на главный поток сервера Paper
│   └── impl/                       # Реализации инструментов (файлы, YAML, архивы, логи, сервер/RCON, игроки, плагины, скиллы)
├── skills/SkillManager.java        # Динамические навыки агента в plugins/MattikAgent/skills/<name>/SKILL.md
├── rcon/RconClient.java            # TCP Source RCON-клиент с авто-детекцией из server.properties
├── quota/TokenQuotaManager.java    # Скользящее окно квот токенов (quotas.json)
└── diagnostics/AgentDebugLogger.java # JSON-логирование событий агента и LLM (agent-debug.log)

src/main/resources/
├── plugin.yml                      # Манифест Paper-плагина
└── config.yml                      # Конфигурация по умолчанию (discord, llm, security, agent, quotas)

src/test/java/org/vaylorm/mattikagent/
├── agent/EconomyPruningTest.java      # Тесты pruning, усечения, smartCompact
├── config/AgentConfigTest.java        # Значения по умолчанию и парсинг config.yml
├── diagnostics/AgentDebugLoggerTest.java # Ротация и GZIP-архивация debug-лога
├── quota/TokenQuotaManagerTest.java   # Резервация квот
├── security/DiscordAccessPolicyTest.java # Политика доступа Discord
├── security/FileSecurityTest.java     # Sandbox, обход корня, симлинки, уникальность бэкапов
├── tools/ToolArgsHelperTest.java      # Извлечение алиасов аргументов
└── tools/impl/FileToolsTest.java      # read_config, edit_file, rollback, YamlTextPatcher

.github/workflows/ci.yml               # GitHub Actions: тесты + сборка fat-jar на JDK 21
```

> ⚠️ `PatchYamlConfigTool.execute` с fallback на Bukkit `YamlConfiguration` в unit-тестах
> падает из-за конфликта версий SnakeYAML (Paper vs test classpath). Поэтому точечный
> текстовый патч вынесен в `YamlTextPatcher` и тестируется отдельно.

## Точки входа и ключевые потоки
1. **Paper-плагин (`MattikAgentPlugin.onEnable`)**: загружает `config.yml` в `AgentConfig`, инициализирует `SecurityManager`, `BackupManager`, `SkillManager`, `ToolRegistry` (17 инструментов), `LLMClient`, `AgentEngine`, `TokenQuotaManager`, запускает `DiscordManager` и регистрирует команду `/agent`.
2. **Standalone CLI (`StandaloneRunner.main`)**: принимает аргументы (`--dir`, `--mode`, `--model`, `--base-url`, `--api-key`, `--session`), читает `plugins/MattikAgent/config.yml`, при наличии `server.properties` с включённым RCON подключает `RconClient` и запускает интерактивный REPL с RCON-инструментами.
3. **ReAct-цикл (`AgentEngine.processQueryWithResult`)**: формирует системный промпт (`llm.system_prompt` + `plugins/MattikAgent/instructions.md` + `<available_skills>`), добавляет историю сессии (`tiger` — Append-Only для Prompt Caching; `economy` — сжатие прошлых шагов), вызывает `LLMClient.chat`, параллельно исполняет `tool_calls` через `CompletableFuture`, отслеживает зацикливания и сохраняет диалог в `plugins/MattikAgent/sessions.json`.

## Команды разработки
- **Сборка плагина и fat-jar (с прогоном тестов):**
  ```powershell
  .\mvnw.cmd clean package
  ```
  (или `mvn clean package`; итоговый JAR с зависимостями: `target/mattik-agent-1.0.0.jar`).
- **Запуск тестов:**
  ```powershell
  .\mvnw.cmd test
  ```
- **Запуск Standalone CLI:**
  ```powershell
  java -jar target/mattik-agent-1.0.0.jar --dir "путь/к/серверу"
  ```
- **CI (GitHub Actions):** `.github/workflows/ci.yml` — на push/PR в `main` прогоняет тесты и собирает `mattik-agent-1.0.0.jar` на JDK 21 (Temurin), затем загружает JAR как артефакт.
- **Бета-релизы:** `.github/workflows/beta-release.yml` — на каждый push в `main` публикует pre-release `v<версия>-beta.<run_number>` с JAR `mattik-agent-<версия>-beta.<run_number>.jar`. Повышение беты до стабильного релиза: ручной workflow `.github/workflows/promote-beta.yml` (Actions → Promote Beta to Stable → Run workflow) или `scripts/promote-beta.ps1` (требует `gh`). При повышении ассет переименовывается в `mattik-agent-<версия>.jar`, а патч-версия в `pom.xml` поднимается на единицу (коммит `chore(release): v<версия>` в `main`), так что следующая бета и стабильный релиз выходят уже с новой цифрой (`1.0.0` → `1.0.1`).

## Конвенции и важные нюансы
- **Релокация пакетов в `pom.xml`:** `maven-shade-plugin` переносит `net.dv8tion.jda`, `okhttp3`, `okio`, `com.fasterxml.jackson`, `org.apache.commons.collections4`, `org.yaml.snakeyaml` в `org.vaylorm.mattikagent.lib.*`, чтобы не конфликтовать с Paper и другими плагинами.
- **Файловый sandbox:** рекурсивный поиск и листинг из корня `.` запрещены — нужно указывать конкретный каталог из `security.allowed_directories`. Символические ссылки и Windows junction запрещены. Имена резервных копий содержат UUID (`BackupManager`).
- **Главный поток Paper:** любые вызовы Bukkit API (команды консоли, управление плагинами, действия над игроками) должны синхронизироваться на главный поток сервера.
- **Доступ в Discord:** при `discord.allow_all_channel_members: true` любой участник разрешённого канала может управлять агентом. При `false` доступ контролируется через `DiscordAccessPolicy` по `allowed_users` и `allowed_roles`.
- **Секреты:** никогда не хардкодить и не коммитить реальные значения `discord.token`, `llm.api_key` и `rcon.password` из `server.properties`.
- **Детали безопасности:** известные ограничения, границы доверия и актуальная сводка статусов (раздел 12) описаны в `AUDIT_REPORT.md`.
- **Концепции и инварианты:** `docs/CONCEPTS.md` (объясняет, как устроен агент и чего нельзя ломать).
- **Актуально открытые технические пункты (на 2026-12-20):** приоритетные пункты аудита закрыты; CI (GitHub Actions) и 27 unit-тестов добавлены; остаются документационные расхождения (D-01/D-04/D-05) и отсутствие интеграционных тестов на живом Paper/Discord (D-06). Подробности — `AUDIT_REPORT.md`, раздел 12.
- **Намеренно не «чинится»:** `execute_command` без allowlist (C-02) и открытый доверенный канал по умолчанию (C-01) — см. соглашение о доверии выше.

## Видение проекта

Перед разработкой откройте [Vision](docs/vision/README.md), контракты, историю решений и регрессионные сценарии. Сохраняйте творческую свободу доверенных администраторов, не подменяйте доказательства формулировкой модели; не размещайте реальные секреты, конфиги, журналы и персональные данные в репозитории.
