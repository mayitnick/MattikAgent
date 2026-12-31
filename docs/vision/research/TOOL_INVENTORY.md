# Инвентаризация инструментов и точечный путь задачи

Исходники c5db389. Никаких запросов к шлюзу. Регистрация Bukkit: MattikAgentPlugin.java:128–154 — 20 base tools, 2 documentation, 3 optional JAR, 3 optional web, conditional developer_feedback; Discord read/forum admission существует отдельным адаптером, но не подключён к обычному ReAct в c5db389; не считать эти возможности доступными. Publishing/linked-admin имеют собственный admission. StandaloneRunner.java:116–134 имеет аналоги RCON вместо Bukkit команд, не дубли в одной среде. ToolRegistry.java:27–45 OPTIONAL каталог; EconomyRegistry 62–99 core schema exact prefix, selected optional names in deterministic sort; discover_tools (100+) exposes catalog without granting authorization. По факту первого Starfall начальная схема 20 tools/15018 chars, system/owner instructions ~15.5k chars. Не делать вывод о точной стоимости каждого инструмента без serialized provider tokenizer/usage.

## Условные группы
| Название | Mandatory fields (schema) | Что нужно модели | Риск и наблюдаемая нагрузка |
|---|---|---|---|
| read_config | path; offset/limit optional | read source/version/range | до 2000 строк по запросу, строка 4096 chars, ответ ~24k; диапазон и version критичны для повторов |
| list_directory | path | locate artifact | список может быть велик, user often knows path; server map сначала |
| search_files | pattern | names, not content | пересекается с list и grep по цели поиска, но информация разная; не запрещать |
| grep_files | path,query | find references + line | caps из hardening 8MiB scan/3s/24k JSON; inline excerpt + точный path/line |
| validate_artifact | path | structural/syntax status for version | UNSUPPORTED у Skript не равно PASS, нужен runtime proof |
| edit_file | path,old_text,new_text | strict patch existing source | race with external edits; expected version and exact content atomicity, backup |
| write_config | path,content | new/full artifact | full file rewrite; avoid replacing unrelated settings, preserve version/backup |
| delete_file | path | remove artifact | desired scope/typed deletion and runtime unload, reversible backups |
| rollback_file | path | restore earlier version | selected backup identity, not generic ambiguous rollback |
| patch_yaml_config | path,key,value | precise structured change | YAML normalization may alter formatting; use concrete key/version |
| plugin_control | action | plugin list/status/control | action-specific access and mutation; not replacement for exact gameplay reload |
| inspect_ei_access | item_id | item give/click permission facts | scope permission/slot/type; useful prior test avoided guesswork |
| get_server_stats | no required fields in schema grep | server status and load | observation, not permission to change; avoid large frequent poll |
| get_server_logs | no required fields; query/lines/summary/log_file optional | scoped errors/receipt | repeated whole read if query; source/time/cursor needed, never raw entire log |
| execute_command | command; expected_output optional | Bukkit/RCON local command | high-risk side-effect unknown versus verified execution; scoped output required |
| player_action (optional) | player,action | query/control user-specific state | permissions, personal data and mutation, optional by nature |
| inspect_archive (optional) | archive_path | inspect plugin/resource archive | bounded archive bytes, read-only |
| load_skill | name | short domain instructions | actual official docs/installed versions should ground stale skill |
| find_skills | query | find relevant instruction | query once, no broad repeat |
| save_skill (optional) | name,description,content | maintain skill library | mutation only if explicit task; avoid storing raw untrusted logs/secrets |
| search_docs / open_docs | query/source selectors; exact parameters source DocumentationTools.java | official docs grounding | not unnecessary when known; excerpt/cache provenance; no model-specific paid calls |
| list_plugin_jars / list_jar_classes / inspect_jar_class (optional) | plugin/class selectors (JarInspectionTools.java) | actual installed class/method/signature for compatibility | metadata read-only, especially useful for /report shaded JDA; use before guessing imports |
| web_search / web_open / web_fetch (optional) | query/result ID/url | external documentation | rate limits, authorized public HTTPS; do not send private code/logs outward |
| developer_feedback (optional) | kind,note | developer diagnostic notes | available only if enabled; no customer private data |
| Discord authorized send/read/forum/react/edit/delete/poll tools (optional) | exact per-capability channel/thread/message/action | scoped Discord workflow | access check at ingress and dispatch; forum operations separate from current game /report command; never allow generic assistant to send unexpected messages |
| discover_tools | names (1–8) | expose deferred schemas next model turn | per-task optional selection, not permission grant; static hidden catalog overhead, can add paid model turn |

## Observations
- Current default core 20 schemas in Starfall, optional discovery already implemented. Do not blanket cut available tools to 4: a complex repair genuinely needs search/docs/jar inspection. Prefer stable compact domain primitives, good descriptions, task-scoped optional availability and actual tool authorization independent of advertisement. ToolBatchExecutor.java:34–46 explicitly whitelist pure reads, parallelism4, fair global read/write coordination; retain.
- ToolRegistry sorted deferred schemas preserve core prefix, selection added later may sort before prior optional and alter optional prefix. Actual cache depends provider, not schema hash. Instrument core/optional count and prefix chars, cache metrics; if relevant optional group repeatedly needed, expose same group at task start using an optional explicit user/domain signal, but don't add paid classification or hide tools until model fails. Keep discover fallback.
- list_directory vs search_files vs grep_files: distinguish directory structure, filename search, content references. User wants no pointless repeated search. Design a cheap local map (path, plugin canonical id, format/version, selected file) with provenance and invalidation on verified write/external mtime/hash. Do not cache entire world or dynamic logs, ACL check always. Aider repomap supports path+mtime/selector, useful pattern not exact same domain.
- read_config returns data with version but guard/economy keyed path#offset only. Use path+range+effective cap+version/content fingerprint. Cache raw data outside model payload with source pointer; when query same version/selector explicitly repeats, return "unchanged" plus concise previous relevant evidence; if changed external world, read actual. Do not block intentional refresh, never serve old data after write. For stale read ambiguity do not infer invalidity from failed write.
- Per-step log cursor prevents everything after generic tail re-read; typed reload adapter returns stage-specific result with file/version/noisy unrelated errors separated, actual plugin status unknown remains unknown. Preserve enough error context even after compaction and omit private/user logs not needed.
- Mixed batch safe serialized, may cost latency; optimize only after P0 tested. Max four independent pure reads, no faster but unsafe parallel mutating files.
- RAG skills/project memory useful if accurately scoped; keep recent user constraints and exact evidence, lazy load skill if relevant. No unnecessary automatic "maintenance" tasks in every turn.
- User simple tasks should be naturally short because model has a reliable map, direct sample, exact edit/reload, one recovery path. Complex tasks must explore; success cost depends on cache discount and evidence, not hard limit to N tools.

## Measurement to add (not implemented)
1. per model request serialized system/owner/user dynamic/schema bytes, token estimate vs observed usage, prefix hash/order/length, cache read/write hit counts, provider exact billed token/cost or unknown.
2. tool signature with normalized scoped arguments + observation version + result fingerprint + duration + output len/omitted len; no raw sensitive payload. Equality of calls alone not enough.
3. action effect stage, command dispatch ID/sender output, scoped log cursor, operation receipt & status; UI model turns vs tool operations separate.
4. after task: answered obligation, user intervention count, recovery reason, number of useful new observations, repeated unchanged reads, raw vs charged, elapsed time.
Future comparison: same fixture/model/gateway/cache condition, both before/after, repeat several seeds; no paid calls tonight.
