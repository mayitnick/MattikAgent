# Сравнение девяти открытых агентных харнессов

Дата 31.12.2026. Сравнение по исходникам, не продуктовый бенчмарк. [SOURCES.md](SOURCES.md) содержит commit, прямые ссылки на строки и ограничения для каждого утверждения. Claude Code — документация официального поведения, не in-depth source; OpenClaude неоднозначен/сторонний, не считается восьмым независимым движком.
Обозначения: П = подтверждено кодом по источникам, Н/Д = не установлено данным исследованием. Не означает отсутствия функции в продукте.

## Матрица механизмов, I: управление и инструменты

| Harness | 1. Цикл/завершение | 2. Пакеты и параллельность | 3. Результат/effect | 4. Retry / recovery | 5. Повторы и прогресс |
|---|---|---|---|---|---|
| OpenCode 2.7.0 | runner/llm explicit outcome reducer: Completed/Retry/Reloaded/OutputLimit/EmptyResponse/Compacted | step publishes tool call then streams execution; scoped fibers | append durable event, ordered IDs, tool error = result; no Minecraft effect proof | model-retry classified timeout/DNS/TLS; two empty/length continuations | duplicate event ID reject; semantic state changes; broad semantic dedup Н/Д |
| Pi 1.12.0 | inner tool/steer loop + outer followup, typed finishTurn | sequential tool serializes batch; prepare then parallel ordered Commit | failed per tool; length rejects all; native effect verification Н/Д | one compact-and-retry for overflow/length; abortable transient retry | typed pending queues; per tool loop fingerprint not established |
| DeepSeek Harness | turn/step events, sticky max tokens before dispatch, retry stays step | per-tool parse, exclusive barriers, bounded parallel pool, ordered results | structured tool records/provenance; distinguish NOT_STARTED/OUTCOME_UNKNOWN | allowlisted provider failures, explicit always mode with cancellation | no blind retry, preserve source event seq; exact content novelty Н/Д |
| Codex CLI | pending steering, sampling + compaction, next step vs finish | shared read/exclusive gate, cancellation, budget recheck | response/settlement recorded, external game proof Н/Д | Retry-After, recoverable connection backoff, flag-limited unbounded ConnectionFailed | separation of continuation/budget; generalized semantic dedup Н/Д |
| Hermes | explicit preflight/API/tool/finish phases, grace at budget | segmented parallel/read & sequential barriers, ordered results | persist assistant before executing, persist results before model, stop gates | durable outage budget, auto-resume only specific reason, opt-in | fingerprint normalized outputs; detects compaction→re-read and stops elective compaction not task |
| OpenHands SDK | conversation run loop + finish hook veto, pause, inbox, stuck detector | per-resource locks or tool-name mutex, bounded pool ordered results | Action/Observation events, typed tool errors, approval pending | corrective MessageEvent for malformed, pause at boundary; retry details Н/Д | five patterns same action/obs, errors, monologue, alternating pairs, overflow |
| Aider | interactive edit + concrete lint/test reflection max3 | parse/dry-run/edits; partial writes possible, wrong-file fallback | auto-commit and lint/test, not functional game proof | bounded reflected errors; classified transport retry, overflow separate | repo map caches selectors + mtime; no long task semantic invariant established |

React-native abstractions differ: Aider is more structured edit workflow, not an overnight scheduler. Codex/Pi/OpenHands/Hermes/DeepSeek/OpenCode general agents; every one needs a domain adapter for actual game effects. We cannot rank models or compare speed from source.

## Матрица механизмов, II: контекст и долговечность

| Harness | 6. Context / compaction | 7. Cache / stable prefix | 8. Stop/steer/approval | 9. Checkpoint/resume | 10. Metering/telemetry |
|---|---|---|---|---|---|
| OpenCode | measured same-model usage anchor+tail estimate; optional precomputed summary | optional precompute cached prefix, discard stale | decline stops; typed recovery | stale tool close as aborted, preserves metadata | separate uncached/read/write/reasoning/output, provider billing preferred; even compaction attempts |
| Pi | retained recent budget, legal batch boundary, compact generation | context projection stable around append; provider cache guarantees Н/Д | steering during loop, followup after; abort | persistent JSONL tree/id/parent, summary marker, rollback on disk failure | message_end, usage, retry events + timings |
| DeepSeek | model-visible surface append replacement references source seq; route change and generation gate | compact before route change, raw provenance; provider hit guarantees Н/Д | steer next-step, followup next-turn, inject without wake, cancel keepInbox | flush before effects, repair unmatched calls, no blind replay | durable assistant usage/retry projection, estimated prune cost |
| Codex | coherent replacement history, user input placement, bounded compaction retry | explicit cache key policy, not provider claim | steering/queue, cancellation, journal before terminal | recorded noncancelled local turn recovery only | turn timing, usage, retry transport |
| Hermes | optional vs required compaction, compaction livelock detector | stable system/tool set + typed cache boundary; rebuild on tool change | soft stop vs candidate stop gates | durable per-route budget/CAS, scoped child autoresume default off | phase, activity, guard/outage state; raw cost details beyond inspected source Н/Д |
| OpenHands | condenser references forgotten event IDs, summary atomic boundaries | provider-specific system/static vs dynamic cache markings | pause boundary/mid-call interrupt, confirmation hooks | locked event journal, known parent/unique IDs; pending approvals | explicit summary request attempt IDs; raw model debug may leak, do not copy; full price accounting Н/Д |
| Aider | background summary replace only still-current snapshot; cap can discard earlier history | ordered stable prompt chunks & cache-control breakpoints | user decides reflection on lint/test, interactive workflow | Git edit state/commit, no durable MC effect or general overnight resume | estimated token budget, retry limits, lint/test output; price cache specifics Н/Д |

Sources are linked in [SOURCES.md](SOURCES.md), exact modules and SHA. Primary sources read across all 7; independently rechecked Pi length, DeepSeek repair, Hermes compaction guard. No real provider model calls.

## Three application traces: comparison as reasoning, not fictional measurements

### Scenario 1: «создай простой YAML-предмет и загрузи его»
- Aider suited to deterministic file edit pattern (repo map + relevant file + strict patch + lint/test). But its fallback match other in-chat files and partial write semantics unacceptable for game YAML. Mattik already uses version/atomics, preserve.
- Pi/DeepSeek/Codex: model gets few directly relevant file sample and schema tools, batch validates, execute write, evidence read/reload, next step. Do not copy streaming writes or automatic git commits.
- Hermes stop candidate gate: if user asks load and exact version proof is present, accept DONE without requiring unsolicited player test. If requires actual behavior, one narrow scoped game test or WAITING_VERIFICATION with exact request.
- Current Mattik risk: huge global schema/instructions, first fresh log/search pruned and repeat guard; requirement manual ACK regardless actual goal wording. Proposed: stable small default toolset only if discovery genuinely reliable and cost measured; use existing typed read/reload and receipts; no mandatory plan or redundant generic search. Target measure: baseline useful operations ~5–8 (not hard cap), no redundant verification of same version, raw/billed separate.

### Scenario 2: сложный Skript/Discord /report, ошибки и шум
- DeepSeek not-started vs unknown recovery prevents blindly repeating changes after crash. Pi length whole-batch rejection prevents partial YAML/Skript.
- OpenHands finish hook and Hermes candidate gate allow reinjecting direct evidence «reload named missing, exact command available; inspect last target errors», without user interrupt. Avoid stuffing enormous log, preserve source/path/line and actual correction step.
- Hermes compaction re-read guard is specifically useful: when model rereads data we removed, pause elective pruning not whole task. User wants creative freedom; if new content genuinely differs, allow exploration.
- Codex/OpenHands shared/exclusive or resource locks: parallel independent content reads if stable scope; serialize Bukkit commands/mutations across users to preserve correctness.
- Historical live scenario: a script initially failed and was eventually confirmed by an administrator after manual continuations; no model race is established. New acceptance: deterministic false reload→error→fix→success report; terminal candidate honored only when obligation satisfied. Separate artifact syntax unsupported, load unknown, functional confirmed; user observation can settle behavior of current version without fabrication.

### Scenario 3: ночная задача с 100+ операциями и outage
- DeepSeek + Hermes: durable semantic journal before effects, recovery NOT_STARTED vs OUTCOME_UNKNOWN; provider wait persisted with wake time, owner/scope and attempt; after restart reconstruct compact view, not entire payload. Hermes auto-resume default off, applies scoped reasons only; not copy hard max2/6h limits mechanically.
- Codex outage/backoff distinct from user stop and recovery local preconditions, Pi independent followup queue vs steering; OpenCode per-provider retry classes; OpenHands pause boundary.
- Current Mattik stores inFlight before batch (good); whole JSON rewrite and no terminalReason persisted correctly; LIMITED can delete safe checkpoint. Refactor smallest: durable state and explicit next action, fsm emits reason; guarantee at-most-no-blind-replay, not exactly once. Queued provider waiting releases worker only when safe, compare stale correction captured before next request. No universal hard token/time/iteration ceiling beyond owner request/provider limits; bounded retries per failed step. Test outage then recovery with no paid calls using FakeModel.

## Decision matrix: adopt / adapt / reject
| Priority | Mechanism | Source | Decision and tradeoff |
|---|---|---|---|
| P0 | Explicit step outcome reducer & final candidate | Hermes, OpenCode, OpenHands, Pi | Adopt smallest typed interface; replace tangled return conditions incrementally. Risk of another over-layer: one decision owner, no duplicate gates. |
| P0 | No dispatch malformed/truncated batch | Pi, DeepSeek; current Mattik | Preserve whole-batch preflight; add explicit finish admission; never copy per-tool partial writes. |
| P0 | Stop/evidence scope separates dispatch, load, effect | Hermes candidate, DeepSeek provenance; local defect | Adapt. Only current artifact/version can satisfy obligation; admin observation separate from automatic proof, don't require fake reload evidence. |
| P0 | Durable intent/result & NOT_STARTED vs UNKNOWN | DeepSeek/Hermes/Codex | Preserve inFlight and improve per-action journal. No blind replay/fork rollback; fsync cost measured; don't fsync all token stream. |
| P0 | Detect compaction-created livelock | Hermes | First fix existing Economy fresh-output loss. Then observe novelty, pause elective compaction if fits. Don't punish repeated polling; do not copy exact 64-char/5% threshold unmeasured. |
| P1 | Read cache version/selector | Aider repo map, DeepSeek immutable projection | Instrument & test before enabling cache. Path alone is insufficient; user/ACL, canonical version hash, range, status, external changes. |
| P1 | Context projection from persistent journal | Pi/DeepSeek/OpenHands | Keep raw events/evidence, compact working model view. Maintain stable prefix and exact goal, no arbitrary context squeezing. Avoid large summary tax and speculative paid summary at default. |
| P1 | Request-specific retry and context generation | Pi/OpenCode/Codex | Distinguish outage, permanent error, unsupported protocol, actual tool error; preserve latest result and no unbounded retry of permanent errors. |
| P1 | Durable provider wait and manual controls | Hermes/Codex | Optional scoped default for approved night tasks, release worker safely and atomically claim. User stop never auto-resume. |
| P1 | Billing unknown & usage events | OpenCode/DeepSeek | Persist raw/cached/output/cache-write/charge; distinguish provider reported vs computed estimate; per request attempt, cumulative and slice. |
| P2 | Segmented bounded parallelism | Hermes/OpenHands/Pi/Codex | Current global write gate safer; optimize independent reads only later, profile before change. |
| Reject | Streaming mutating dispatch | OpenCode | Fast but incomplete response can leave partial effects. Stream text/progress only; buffer and preflight full mutating batch. |
| Reject | Fallback patch matched unrelated files / partial edits | Aider | Wrong file alters production. Strict path/hash/dry-run, stage multi-file related job with rollback. |
| Reject | Aggressive summarization or copying fixed context thresholds | Any | Quality degrades (confirmed current bug). Use measured headroom; adaptive strategy, offline regression first. |
| Reject | Treat successful Git/dispatch/format as working mechanic | All external coding tools | Game requires scoped domain observations, fake Discord/MC during offline tests, no invented receipts. |

No evidence the external systems are categorically better at Minecraft; recommendation based on architecture and concrete local defects. Strongest matches: Hermes for compaction livelock/candidate completion, DeepSeek for event/projection/recovery semantics, Pi for tool failure and minimal loop, Codex/OpenHands for isolation/validation/steering. Aider useful compact artifact map.

## Дополнительное углубление: Gemini CLI и Cline (итого 9 source-level)
| Harness | 1. Цикл/завершение | 2. Пакеты и параллельность | 3. Результат/effect | 4. Retry / recovery | 5. Повторы и прогресс |
|---|---|---|---|---|---|
| Gemini CLI 0.74.1 | no tools → optional next-speaker classifier, one corrective loop cue | contiguous parallel groups, schedule/terminal approval barriers, reapproval changed args | tool IDs recorded, interrupted markers; no MC effect proof | typed quota/5xx/transient jitter/fallback | periodic patterns k=1..5 and streaming repeat; optional paid judge, args not effect |
| Cline 4.1.30 | unlimited opt-in optional iterations, typed interrupted/unknown/max-tokens/error, final reminders | entire call preparation + adjacent parallel groups/sequential barriers, approval each scoped call | terminal tool only after success, server-side tool metadata distinct; may allow calls after max-tokens (reject for Mattik) | retry only transient without visible partial/provider activity; abortable backoff1–15s | sorted args consecutive, separate mistake counter with continue/reset or stop |
| Harness | 6. Context / compaction | 7. Cache / stable prefix | 8. Stop/steer/approval | 9. Checkpoint/resume | 10. Metering/telemetry |
|---|---|---|---|---|---|
| Gemini CLI | legacy default0.5 safe split, summary+probe, reject inflated/empty; new contextManager calibrated measured usage | prompt base units/actual prompt count; actual provider hit policy unknown | distinct confirmation waits; reapproval binds updated invocation; classify next speaker (optional paid) | unpaired call marker, session recording by ID | input/output/cached/thought/tool/total, no real benchmark |
| Cline | old prefix/new entries fold after prior summary; deterministic file manifest, summarizer provider-specific budget | cache accounting, exact provider prefix policy unknown | policy and per-call approval callback fail-closed, correlation IDs; user continue/reset | message repair, chat-only vs worktree checkpoint with branch precondition | usage delta read/write/reasoning/cost; restore floor, child vs primary/session aggregate |
Pinned sources and links [SOURCES.md](SOURCES.md).
What these add beyond first seven: a cheap alternating tool cycle detector and targeted one-time change-method cue (Gemini), approval bound to mutated invocation, separate next-speaker continuation (do not copy LLM judge and extra paid classifier); Cline provides transport attempt vs observable effect boundary and cumulative file-operation manifest carried across compactions. Neither needs to mandate a big plan per simple tool call. Strong caution: Gemini optional next-speaker classifier could influence perception of initiative in some harness configurations but is **not proof** a particular historical model or deployment was using it. Cline may allow calls after max-tokens/error and partial sibling denial; reject this in production Mattik. Keep read/version-aware guard, never backtrack to consecutive args only.
