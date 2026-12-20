# 🦊 MattikAgent

**Автономная ИИ-агентная среда для администрирования Minecraft-сервера Mattik (Paper 1.21.1).**

> Ты пишешь в Discord или консоль «почини квест, который ломается» — а агент сам читает конфиги,
> правит YAML, перезагружает плагин, проверяет логи и отчитывается, что всё работает.

<p align="center">
  <a href="https://github.com/mayitnick/MattikAgent/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/mayitnick/MattikAgent/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <img alt="Java" src="https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white">
  <img alt="Paper" src="https://img.shields.io/badge/Paper-1.21.1-4B9CD3?logo=minecraft&logoColor=white">
  <img alt="Maven" src="https://img.shields.io/badge/Maven-3.9-C71A36?logo=apachemaven&logoColor=white">
</p>

---

## ✨ Что это такое

**MattikAgent** — это LLM-агент с ReAct-циклом (Reason + Act), который живёт прямо на сервере.
Он не просто отвечает на вопросы — он **выполняет работу**: исследует файлы, меняет конфиги,
перезагружает плагины, смотрит логи и доводит задачу до конца.

Работает в двух режимах:

- **Paper-плагин** — «из коробки»: команда `/agent` в игре/консоли и бот в Discord
  (через DiscordSRV или встроенный JDA).
- **Standalone CLI** — отдельный консольный агент, который управляет настоящим сервером
  через **RCON**, даже без запущенного Paper.

Думает любая OpenAI-совместимая модель: локальный Antigravity Manager, Gemini, OpenAI,
DeepSeek, Groq, OpenRouter — что угодно с endpoint `/chat/completions`.

---

## 🚀 Почему это удобно

- **Один запрос — полный цикл.** Прочитал файлы → внёс правку → перезагрузил плагин →
  проверил логи → отчитался. Без ручных шагов.
- **Параллельные инструменты.** Несколько вызовов (`read_config`, `get_server_logs` и др.)
  выполняются одновременно — быстро.
- **Два режима контекста.**
  - 🐯 **Tiger** (по умолчанию) — полный контекст, append-only история, **Prompt Caching**
    ради скорости и экономии на кэше.
  - 🍃 **Economy** — агрессивное сжатие старых шагов ради экономии токенов.
- **Память и навыки.** Диалоги хранятся в `sessions.json`, а сложные рецепты можно
  сохранить в **скиллы** (`plugins/MattikAgent/skills/`) и переиспользовать их за один шаг.
- **Защита от глупостей.** Авто-бэкапы перед правкой, откат к последней копии,
  защита от зацикливания, дедлайн задачи, квоты токенов.
- **Минимум обвязки.** Плагин сам поднимает свой шлюз, DTO не нужны — только API-ключ
  и адрес LLM-шлюза.

---

## 🌟 Как он устроен

```text
Discord #admin-bot  /  /agent ask (в игре или в консоли)
                    │
                    ▼
          [Security & RBAC]
      (доступ по каналам / ролям / ID)
                    │
                    ▼
        ┌─────────────────────────┐
        │   AgentEngine (ReAct)   │◀── instructions.md + skills
        └────────────┬────────────┘
                     │  tool_calls (параллельно)
                     ▼
        ┌─────────────────────────┐
        │       ToolRegistry      │  (17 инструментов)
        └────┬──────────────┬─────┘
             ▼              ▼
   Файлы и конфиги    Сервер и игроки
   read/patch/write   stats, logs, консоль
     + бэкапы         (Bukkit main thread или RCON)
                     │
                     ▼
          [LLM] OpenAI-compatible API
```

Подробно про каждую концепцию (режимы, промпт, sandbox, квоты, шлюзы, инварианты) —
в [`docs/CONCEPTS.md`](docs/CONCEPTS.md).

---

## 🛠 Инструменты агента

| Инструмент | Что делает | Заметки |
| :--- | :--- | :--- |
| **`read_config`** | Читает файлы с номерами строк и постранично (`offset`/`limit`). | Маскирует секреты, защита от path traversal. |
| **`write_config`** | Полностью перезаписывает файл новым текстом. | Авто-бэкап в `backups/agent/`. |
| **`edit_file`** | Точечная замена фрагмента (умный поиск с допуском по пробелам). | Авто-бэкап, подсказка ближайшей строки. |
| **`patch_yaml_config`** | Меняет значение ключа в YAML. | Сохраняет комментарии и форматирование. |
| **`delete_file`** | Удаляет файл. | Бэкап в `backups/agent/deleted/`. |
| **`rollback_file`** | Откатывает файл к последней копии. | Возвращает `.bak`. |
| **`list_directory`** | Показывает содержимое папок. | Только разрешённые каталоги. |
| **`search_files`** | Ищет файлы по маске/имени. | — |
| **`grep_files`** | Ищет текст/регулярки внутри файлов. | Потоковое чтение, контекст совпадений. |
| **`inspect_archive`** | Смотрит содержимое `.zip`/`.jar`. | Датапаки, `plugin.yml` и т.п. |
| **`get_server_stats`** | TPS, MSPT, память JVM, онлайн-игроки, миры. | Read-only, работает и по RCON. |
| **`get_server_logs`** | Хвост `latest.log`, фильтр, `.gz`-архивы. | Ограничение по строкам. |
| **`plugin_control`** | `reload`, `info`, `list` плагинов. | Reload идёт через main thread. |
| **`player_action`** | `message`, `title`, `kick`, `teleport_spawn`. | — |
| **`execute_command`** | Любая команда от консоли сервера. | ⚠️ **Без allowlist — намеренно**, см. ниже. |
| **`load_skill`** | Загружает навык из базы знаний. | Встраивается в системный промпт. |
| **`save_skill`** | Сохраняет/обновляет навык. | Атомарная запись. |

У `write_config` / `edit_file` / `rollback_file` есть параметр **`reload_command`** —
правка файла и перезагрузка плагина выполняются **за один шаг**.

---

## ☑️ Соглашение о доверии и ответственности

MattikAgent **намеренно** даёт агенту полную свободу действий на сервере:

- `execute_command` выполняет **любые** консольные команды **без allowlist** и подтверждений;
- агент может менять файлы, перезагружать плагины, действовать над игроками;
- `allow_all_channel_members: true` по умолчанию пускает к агенту любого участника
  разрешённого канала.

Это не недосмотр, а осознанный дизайн: агент должен быть «раскован», чтобы реализовать
любую задумку администратора без помех со стороны плагина.

> **Устанавливая MattikAgent, подключая свой LLM-шлюз и выдавая агенту доступ к серверу,
> вы полностью принимаете на себя ответственность за все его действия, включая
> галлюцинации модели, ошибочные команды и последствия изменений.**
>
> Плагин не является защитным контуром. Реальная защита — приватный Discord-канал,
> резервные копии и ваша собственная осторожность.

---

## ⚡ Быстрый старт

1. **Скопируй JAR** в `plugins/` сервера (скачай из
   [Releases](https://github.com/mayitnick/MattikAgent/releases/latest) —
   `mattik-agent-1.0.0.jar`).
2. **Запусти сервер** один раз — появится `plugins/MattikAgent/config.yml`.
3. **Укажи LLM-шлюз** и Discord в конфиге:

```yaml
llm:
  base_url: "http://127.0.0.1:8045/v1"   # OpenAI-compatible endpoint
  api_key: "YOUR_API_KEY_HERE"
  model: "gemini-3.8-flash"

discord:
  enabled: true
  use_discordsrv: true                 # если установлен DiscordSRV
  token: "YOUR_DISCORD_BOT_TOKEN_HERE"
  channel_ids:
    - "123456789012345678"             # доверенный канал
  allow_all_channel_members: true      # см. соглашение выше
```

4. **Готово.** Пиши в доверенный Discord-канал (или `/agent ask ...` в игре/консоли):

```text
почини квест, который ломается при старте
сколько сейчас TPS и кто онлайн?
проверь логи на ошибки после последней перезагрузки
```

> Полный актуальный список параметров и значения по умолчанию — в
> [`src/main/resources/config.yml`](src/main/resources/config.yml).

---

## 🎮 Команды

**В игре / в консоли:**

| Команда | Назначение |
| :--- | :--- |
| `/agent ask <запрос>` | Отправить задачу агенту |
| `/agent status` | Статус агента, модели и Discord-шлюза |
| `/agent reload` | Перезагрузить `config.yml` без рестарта сервера |
| `/agent stop` | Экстренная остановка задачи |
| `/agent softstop` | Мягкая остановка: агент подводит итоги |
| `/agent rollback <путь>` | Откатить файл к последней копии |
| `/agent clear` / `compact` | Очистить / сжать историю диалога |
| `/agent model [имя]` | Показать или сменить модель LLM |
| `/agent skills` / `skill <имя>` | Список и просмотр навыков |

**В Discord:** `!stop`, `!softstop`, `!clear`, `!compact`, а также `!model` (в шлюзе DiscordSRV).

---

## 💻 Standalone CLI (без сервера)

```bash
java -jar target/mattik-agent-1.0.0.jar --dir "путь/к/серверу"
```

Полезные флаги: `--mode tiger|economy`, `--model <имя>`, `--base-url <url>`,
`--api-key <key>`, `--session <id>`. При наличии `server.properties` с включённым RCON
инструменты сервера работают через **RCON** — можно управлять живым сервером из терминала.

---

## 📦 Сборка и тесты

Нужна **Java 21** и **Maven**:

```bash
mvn clean package     # сборка fat-jar + тесты
mvn test              # только тесты
```

Итоговый JAR с зависимостями: `target/mattik-agent-1.0.0.jar`.

> Сейчас в репозитории **27 unit-тестов** (sandbox, RBAC, pruning, квоты, диагностика,
> конфиг, файловые инструменты, YAML-патчер). В CI на GitHub Actions (`.github/workflows/ci.yml`)
> тесты и сборка fat-jar запускаются автоматически на каждый push и PR в `main`.
> Интеграционных тестов на живом Paper/Discord пока нет.

---

## 🧪 Релизы и бета-сборки

- **Стабильные релизы** — теги `v1.0.0`, `v1.1.0`, … с приложенным `mattik-agent-<версия>.jar`.
- **Бета-сборки** — автоматически на **каждый push в `main`**: workflow
  `.github/workflows/beta-release.yml` собирает JAR, прогоняет тесты и публикует
  **pre-release** с тегом `v<версия>-beta.<N>` (N — номер запуска GitHub Actions).
  Их видно в разделе [Releases](https://github.com/mayitnick/MattikAgent/releases) с пометкой *Pre-release*.

Когда бета готова стать стабильной — «повысьте» её скриптом
[`scripts/promote-beta.ps1`](scripts/promote-beta.ps1):

```powershell
# последняя бета -> стабильный релиз v<версия>
.\scripts\promote-beta.ps1

# или конкретная бета, с ручным тегом и заголовком
.\scripts\promote-beta.ps1 -BetaTag v1.0.0-beta.7 -StableTag v1.0.0 -Title "MattikAgent 1.0.0"
```

Скрипт берёт JAR из беты, создаёт/обновляет стабильный релиз и (по умолчанию)
удаляет исходную бету. Флаг `-KeepBeta` оставит её, `-DryRun` покажет план без изменений.
Требуется `gh` с `gh auth login`.

---

## 📚 Документация

| Документ | О чём |
| :--- | :--- |
| [`AGENTS.md`](AGENTS.md) | Карта проекта, стек, точки входа, конвенции для агентов-разработчиков |
| [`docs/CONCEPTS.md`](docs/CONCEPTS.md) | Все концепции: ReAct-ядро, режимы, промпт, tools, sandbox, квоты, шлюзы, инварианты |
| [`AUDIT_REPORT.md`](AUDIT_REPORT.md) | Аудит, статусы и история исправлений (раздел 12 — актуальная сводка) |

---

## 🤝 Вклад

Проект открыт для идей и PR. Если нашли баг — откройте issue на GitHub.
