# Концепции MattikAgent

Документ для агентов и разработчиков: объясняет **как думает** MattikAgent, из каких
концепций он собран и какие инварианты нельзя нарушать. Если нужно «просто быстро
поправить код» — сверяйтесь с этим файлом, чтобы не сломать замысел.

> **Девиз проекта:** агент свободен. `execute_command` без allowlist и открытый
> доверенный канал — осознанный дизайн, а не дыра. Устанавливая плагин, подключая свой
> LLM-шлюз и давая агенту доступ к серверу, владелец полностью берёт на себя
> ответственность за действия агента и галлюцинации модели. Подробности —
> `README.md` (раздел «Соглашение о доверии и ответственности»).

---

## 1. ReAct-ядро (`AgentEngine`)

Классический цикл **Reasoning + Acting**: модель получает системный промпт и историю,
решает — вызвать инструменты или дать финальный ответ.

- **Параллельные tool_calls.** Если модель вернула несколько вызовов в одном ответе,
  они исполняются параллельно через `CompletableFuture`. Не переводите это в
  последовательность — это часть «турбо»-дизайна.
- **Режимы:**
  - `tiger` (по умолчанию) — **append-only** история: старые шаги не переписываются,
    стабильный префикс промпта попадает в **Prompt Caching** модели. Никаких пауз
    между шагами.
  - `economy` — **sliding-window pruning**: старые шумные выводы (логи, grep, листинги)
    сжимаются до короткой сводки; актуальные `read_config` и свежие модификации
    остаются полными. Между шагами — пауза `step_delay_ms` (RPM-защита).
- **Защита от зацикливания.** Сигнатура действия = `toolName:target#argsHash`.
  3 повтора подряд → в результат кладётся `loop_warning`; 6 повторов → принудительная
  остановка цикла и финальная сводка (`askFinalSummary`).
- **Пустые ответы.** Если модель не дала ни текста, ни tool_calls — до двух попыток
  guidance-сообщения; ответ, оборванный по `finish_reason=length`, просим продолжить.
- **`smartCompact`.** При превышении порога символов контекста (tiger ~450k, economy
  ~180k) ранние шаги сворачиваются в `<conversation-checkpoint>`, хвост остаётся.
  Граница хвоста выравнивается, чтобы не начинать массив с `role="tool"`.
- **Сессии.** Ключ — `sessionId` (`discord_<channelId>`, `player_<uuid>`, `console`,
  `cli_admin`). Хранятся в `plugins/MattikAgent/sessions.json`, таймаут неактивности 4 ч.
- **`trimHistory`.** История обрезается по `max_history_messages` **до** сохранения на
  диск (не после — чтобы на диске не оставалось лишнего).

## 2. Системный промпт

Собирается в `AgentEngine.buildSystemPrompt()` в строгом порядке, чтобы не ломать
prompt cache:

1. `llm.system_prompt` из `config.yml` (главный характер/цель агента);
2. статичные правила ReAct (TURBO, BIAS FOR ACTION, END-TO-END, SELF-VERIFICATION);
3. `<available_skills>` из `SkillManager` (если есть скиллы);
4. `plugins/MattikAgent/instructions.md` — **самый изменчивый блок, всегда в конце**,
   чтобы его правки не сбрасывали кэш шапки.

`instructions.md` создаётся при первом старте, если его нет; агент сам может дописывать
его через `edit_file`/`write_config` (стиль, правила перевода, цветовые стандарты).

## 3. Инструменты (`ToolRegistry`)

17 инструментов; каждый — `AgentTool` (имя, описание, JSON Schema, `execute`).
Реестр отдаёт схему в формате Function Calling.

**Файлы/конфиги:** `read_config` (постранично, номера строк, маскировка секретов),
`write_config`, `edit_file` (fuzzy-whitespace + подсказка ближайшей строки),
`patch_yaml_config` (точечный текстовый патч YAML), `delete_file`, `rollback_file`,
`list_directory`, `search_files`, `grep_files`, `inspect_archive` (zip/jar).

**Сервер:** `plugin_control`, `get_server_stats`, `get_server_logs` (tail/gz/фильтр),
`execute_command` (**без allowlist — намеренно!**), `player_action`.

**Знания:** `load_skill`, `save_skill`.

**Ключевые детали:**
- `write_config` / `edit_file` / `rollback_file` поддерживают `reload_command` —
  правка + перезагрузка плагина за один шаг.
- `ReadConfigTool.maskSensitiveLine` маскирует пароли/токены/`rcon.password` перед
  отдачей в LLM.
- Все инструменты с Bukkit-API идут через `PaperMainThreadExecutor` (главный поток).
- В Standalone-режиме серверные инструменты работают через **RCON** (`RconClient`).

## 4. Файловый sandbox (`SecurityManager`)

- Белый список `security.allowed_directories`, чёрный — `security.forbidden_files`.
- Абсолютные пути и `..` запрещены; корректный путь обязан лежать внутри корня сервера.
- **Корень `.`** запрещён для рекурсивных инструментов (`grep_files`, `search_files`,
  `list_directory`) — указывайте конкретный каталог из allowlist.
- **Symlink/junction** запрещены: для существующих компонентов сверяется real path.
- Остаточный риск TOCTOU между проверкой и операцией признан в `AUDIT_REPORT.md`.

## 5. Квоты (`TokenQuotaManager`)

Скользящее окно (`quotas.window_hours`), лимиты по умолчанию/пользователям/ролям.
- **Резервация:** перед запуском запроса шлюзы делают `reserve(userId, 5000)`, а
  `checkQuota` учитывает зарезервированные токены — параллельные запросы одного
  пользователя не могут обойти лимит. После завершения — `releaseReservation`, затем
  `recordUsage`.
- `quotas.json` пишется атомарно (temp + `ATOMIC_MOVE`).

## 6. Discord-шлюзы

`DiscordManager` выбирает `DiscordSRVGateway` (если установлен DiscordSRV) либо
`StandaloneJDAGateway` (JDA по токену). Логика сообщений/команд общая.

- **Доступ:** `allow_all_channel_members: true` (по умолчанию) пускает любого в
  разрешённом канале; при `false` — `DiscordAccessPolicy` по `allowed_users` и
  `allowed_roles` (ID точнее; имена ролей с точным регистром тоже поддержаны).
- **Защита от публичного канала:** если канал виден `@everyone` и
  `allow_public_channel: false`, агент отказывается отвечать и просит сделать канал
  приватным.
- **Очередь по каналу:** запросы одного канала идут последовательно через
  `channelPipelines`, чтобы не было гонки за историю и файлы.
- **Системные команды:** `!compact`, `!stop`, `!softstop`, `!clear`, (DiscordSRV)
  `!model`. Они обрабатываются до квот, но проходят проверку доступа.
- **UI:** прогресс-эмбед с шагами, heartbeat для долгих задач, финальный ответ
  разбивается на части, если длиннее лимита Discord.
- **Надёжность:** async-цепочки обёрнуты в `whenComplete`/`exceptionally`, чтобы
  heartbeat и `stepFut` освобождались даже при ошибке.

## 7. LLM-клиент (`LLMClient`)

- Нативный `java.net.http.HttpClient`, OpenAI-совместимый `/chat/completions`.
- **Ретраи** 3 раза на 429/5xx с разбором `cooldown wait` и `Retry-After`.
- **Отмена:** запрос идёт через `sendAsync` и прерывается по сигналу `cancelTask` /
  `shutdown` (`cancelAll`).
- **Логирование:** по умолчанию в `agent-debug.log` — только метаданные
  (`request_chars`/`response_chars`); полные тела — только при `debug_log_payloads: true`.

## 8. Скиллы (`SkillManager`)

Динамические знания в `plugins/MattikAgent/skills/<name>/SKILL.md` (или `<name>.md`).
Скилл — Markdown с front-matter (`name`, `description`). Список скиллов попадает в
системный промпт как `<available_skills>`, агент загружает нужный через `load_skill`.
`saveSkill` пишет атомарно и валидирует имя. Правило: создавать скилл только по просьбе
или после сложной многокомпонентной задачи — не на разовые правки.

## 9. Диагностика (`AgentDebugLogger`)

JSONL в `plugins/MattikAgent/agent-debug.log` с redaction известных секретов
(токены, API-ключи, пароли), ротация с GZIP-архивацией в `logs-archive/` и лимитом
числа архивов.

## 10. Параметры безопасности и устойчивости (`config.yml`, секция `security`)

| Ключ | Назначение |
|---|---|
| `max_iterations` | лимит шагов ReAct за один запрос |
| `max_task_minutes` | общий дедлайн задачи (мин), после — финальная сводка |
| `max_tool_argument_chars` | лимит размера аргументов одного вызова инструмента |
| `debug_log_payloads` | писать ли полные тела запросов/ответов LLM в debug-лог |

## 11. Standalone CLI (`StandaloneRunner`)

Работает без Minecraft-сервера: `--dir`, `--mode`, `--model`, `--base-url`,
`--api-key`, `--session`. Авто-детект RCON из `server.properties`. Свои команды:
`/mode`, `/model`, `/skills`, `/skill`, `/rcon`, `/status`, `/compact`, `/clear`,
`/exit`.

## 12. Инварианты — чего не делать

- ❌ Не добавлять allowlist для `execute_command` — это свобода агента.
- ❌ Не закрывать `allow_all_channel_members` по умолчанию «для безопасности».
- ❌ Не ломать порядок системного промпта (instructions.md — всегда в конце).
- ❌ Не превращать параллельные tool_calls в последовательные.
- ❌ Не возвращать чтение всего файла в память в `ReadConfigTool`/`GrepFilesTool`.
- ❌ Не писать `sessions.json`/`quotas.json`/`SKILL.md` неатомарно.
- ❌ Не вызывать Bukkit API из фоновых потоков — только `PaperMainThreadExecutor`.

---

*Аудиторские статусы и история исправлений — в `AUDIT_REPORT.md` (раздел 12 — актуальная сводка). Сборка и запуск — в `README.md`. Правила для агентов-разработчиков — в `AGENTS.md`.*
