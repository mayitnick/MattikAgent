package org.vaylorm.mattikagent.workflow;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Local-only workflow runner. Call on one worker, never on a Paper or Discord event thread. */
public final class WorkflowService implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private static final Duration GRACE = Duration.ofMinutes(10);
    private static final int PLANS = 64, RECORDS = 512, INBOX = 128, BATCH = 15, TICK_BATCH = 4;
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_:.@-]{1,160}");
    private final Path file;
    private final Clock clock;
    private final ApprovedSource source;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private State state;
    private boolean closed;

    public enum Trigger { MANUAL, ONCE, DAILY }
    public enum Action { NOTE, SOURCE }
    public record Spec(Trigger trigger, String localTime, String zone, Action action, String argument) {
        public Spec {
            Objects.requireNonNull(trigger);
            Objects.requireNonNull(action);
            Objects.requireNonNull(argument);
            if (action == Action.SOURCE) requireId(argument);
            else if (argument.isBlank() || argument.length() > 350 || argument.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Некорректный текст заметки.");
            if (trigger == Trigger.MANUAL) {
                if (localTime != null || zone != null) throw new IllegalArgumentException("Ручной запуск без расписания.");
            } else {
                if (!ZoneId.getAvailableZoneIds().contains(zone)) throw new IllegalArgumentException("Нужен часовой пояс IANA.");
                if (trigger == Trigger.ONCE) LocalDateTime.parse(localTime);
                else LocalTime.parse(localTime);
            }
        }
    }

    /** Source keys are configured by the host, never channel names inferred by the model. */
    public interface ApprovedSource {
        boolean mayRead(String actorId, String sourceKey);
        SourceBatch read(String actorId, String sourceKey, String cursor, int limit) throws IOException;
    }
    public record SourceItem(String reference, String text) {
        public SourceItem {
            if (reference == null || reference.isBlank() || reference.length() > 240
                    || reference.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Недопустимый источник.");
            if (text == null || text.isBlank() || text.length() > 350
                    || text.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Недопустимый текст.");
        }
    }
    public record SourceBatch(String nextCursor, List<SourceItem> items) {
        public SourceBatch {
            if (nextCursor == null || nextCursor.length() > 160 || nextCursor.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("Недопустимая позиция чтения.");
            items = List.copyOf(items);
            if (items.size() > BATCH) throw new IllegalArgumentException("Слишком много записей.");
        }
    }
    public static ApprovedSource noSource() {
        return new ApprovedSource() {
            @Override public boolean mayRead(String actorId, String sourceKey) { return false; }
            @Override public SourceBatch read(String actorId, String sourceKey, String cursor, int limit) { throw new SecurityException(); }
        };
    }

    private record Draft(String id, String owner, Spec spec, String expires) {}
    private record Plan(String id, String owner, Spec spec, String next, String cursor, boolean enabled) {}
    private record Receipt(String planId, String key, String status, String at) {}
    private record Entry(String id, String planId, String owner, SourceItem item) {}
    private record State(int version, Map<String, Draft> drafts, Map<String, Plan> plans, List<Receipt> runs, List<Entry> inbox) {
        State() { this(1, new LinkedHashMap<>(), new LinkedHashMap<>(), new ArrayList<>(), new ArrayList<>()); }
        State copy() { return new State(1, new LinkedHashMap<>(drafts), new LinkedHashMap<>(plans),
                new ArrayList<>(runs), new ArrayList<>(inbox)); }
    }

    public WorkflowService(Path stateFile, Clock clock, ApprovedSource source) throws IOException {
        this.file = stateFile.toAbsolutePath().normalize();
        this.clock = Objects.requireNonNull(clock);
        this.source = Objects.requireNonNull(source);
        Files.createDirectories(file.getParent());
        lockChannel = FileChannel.open(file.resolveSibling(file.getFileName() + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired = null;
        try {
            acquired = lockChannel.tryLock();
            if (acquired == null) throw new IOException("Хранилище workflow уже открыто.");
            state = load();
        } catch (IOException | RuntimeException e) {
            lockChannel.close();
            throw new IOException("Не удалось открыть хранилище workflow.", e);
        }
        lock = acquired;
    }

    public synchronized String handle(String actorId, String requestId, String arguments) {
        try {
            requireOpen();
            requireId(actorId);
            requireId(requestId);
            if (arguments == null || arguments.length() > 1024) throw new IllegalArgumentException();
            String[] parts = arguments.strip().split("\\s+", 2);
            String value = parts.length == 2 ? parts[1] : "";
            return switch (parts[0]) {
                case "preview" -> preview(actorId, parse(value));
                case "approve" -> approve(actorId, value);
                case "run" -> manual(actorId, requestId, value);
                case "pause" -> pause(actorId, value);
                case "list" -> list(actorId, value);
                case "inbox" -> inbox(actorId, value);
                default -> "Workflow: preview | approve <id> | list | run <id> | pause <id> | inbox";
            };
        } catch (IllegalArgumentException | DateTimeException e) {
            return "Некорректный workflow. Пример: preview daily 03:00 Europe/Moscow note Сводка";
        } catch (SecurityException e) {
            return "Workflow или источник недоступен.";
        } catch (IOException e) {
            return "Не удалось сохранить workflow; действие не подтверждено.";
        }
    }

    /** Typed entry for a future schema-only compiler; approval always remains a separate human step. */
    public synchronized String preview(String actorId, Spec spec) throws IOException {
        requireOpen();
        requireId(actorId);
        permitSource(actorId, spec);
        Instant now = clock.instant();
        Optional<Instant> upcoming = next(spec, now);
        if (spec.trigger() != Trigger.MANUAL && upcoming.isEmpty()) throw new IllegalArgumentException();
        State changed = state.copy();
        changed.drafts().values().removeIf(d -> !now.isBefore(Instant.parse(d.expires())));
        if (changed.drafts().size() >= PLANS) return "Слишком много непроверенных черновиков.";
        String id = UUID.randomUUID().toString();
        changed.drafts().put(id, new Draft(id, actorId, spec, now.plus(GRACE).toString()));
        persist(changed);
        return "Черновик " + id + "\n" + spec.trigger() + " "
                + (spec.trigger() == Trigger.MANUAL ? "" : spec.localTime() + " " + spec.zone() + " → " + upcoming.orElseThrow() + " UTC\n")
                + "\n" + spec.action() + ": " + spec.argument() + " → личный локальный inbox"
                + "\nДля подтверждения в течение 10 мин: approve " + id;
    }

    private String approve(String actor, String id) throws IOException {
        requireId(id);
        Draft d = state.drafts().get(id);
        Instant now = clock.instant();
        if (d == null || !d.owner().equals(actor) || !now.isBefore(Instant.parse(d.expires()))) throw new SecurityException();
        permitSource(actor, d.spec());
        String next = next(d.spec(), now).map(Instant::toString).orElse(null);
        if (d.spec().trigger() != Trigger.MANUAL && next == null) throw new IllegalArgumentException();
        if (state.plans().size() >= PLANS) return "Достигнут лимит сохранённых workflow.";
        State changed = state.copy();
        changed.drafts().remove(id);
        changed.plans().put(id, new Plan(id, actor, d.spec(), next, "", true));
        persist(changed);
        return "Workflow включён: " + id;
    }

    private String manual(String actor, String requestId, String id) throws IOException {
        Plan p = owned(actor, id);
        String key = "manual:" + requestId;
        Optional<Receipt> done = state.runs().stream().filter(r -> r.planId().equals(id) && r.key().equals(key)).findFirst();
        if (done.isPresent()) return "Этот запуск уже обработан: " + done.get().status();
        if (!p.enabled()) return "Workflow на паузе.";
        return "Ручной запуск: " + execute(p, key, p.next(), false);
    }

    private String pause(String actor, String id) throws IOException {
        Plan p = owned(actor, id);
        State changed = state.copy();
        changed.plans().put(id, new Plan(id, actor, p.spec(), p.next(), p.cursor(), false));
        persist(changed);
        return "Workflow поставлен на паузу: " + id;
    }

    private String list(String actor, String args) {
        if (!args.isEmpty()) throw new IllegalArgumentException();
        List<String> rows = state.plans().values().stream().filter(p -> p.owner().equals(actor)).limit(12)
                .map(p -> p.id() + " · " + p.spec().trigger() + " · " + (p.enabled() ? "включён" : "на паузе")
                        + (p.next() == null ? "" : " · " + p.next())
                        + state.runs().reversed().stream().filter(r -> r.planId().equals(p.id())).findFirst()
                        .map(r -> " · последний: " + r.status()).orElse("")).toList();
        return rows.isEmpty() ? "Сохранённых workflow нет." : String.join("\n", rows);
    }

    private String inbox(String actor, String args) {
        if (!args.isEmpty()) throw new IllegalArgumentException();
        List<String> rows = state.inbox().reversed().stream().filter(e -> e.owner().equals(actor))
                .filter(e -> {
                    Plan p = state.plans().get(e.planId());
                    return p != null && (p.spec().action() == Action.NOTE || source.mayRead(actor, p.spec().argument()));
                })
                .limit(5).map(e -> "• " + e.item().text() + " [" + e.item().reference() + "]").toList();
        return rows.isEmpty() ? "В локальном inbox пока пусто." : String.join("\n", rows);
    }

    /** One bounded scheduler tick. Missed runs outside GRACE are skipped, not replayed. */
    public synchronized void tick() throws IOException {
        requireOpen();
        Instant now = clock.instant();
        List<Plan> due = state.plans().values().stream().filter(Plan::enabled).filter(p -> p.next() != null)
                .filter(p -> !Instant.parse(p.next()).isAfter(now)).sorted(Comparator.comparing(p -> Instant.parse(p.next())))
                .limit(TICK_BATCH).toList();
        for (Plan p : due) {
            Optional<Instant> last = latest(p.spec(), now);
            Instant scheduled = last.filter(i -> !i.isBefore(Instant.parse(p.next()))).orElse(Instant.parse(p.next()));
            String key = "scheduled:" + scheduled;
            String after = p.spec().trigger() == Trigger.ONCE ? null : next(p.spec(), now).map(Instant::toString).orElse(null);
            execute(p, key, after, Duration.between(scheduled, now).compareTo(GRACE) > 0);
        }
    }

    private String execute(Plan p, String key, String next, boolean skip) throws IOException {
        State changed = state.copy();
        String status = skip ? "пропущен (опоздание)" : "выполнен";
        String cursor = p.cursor();
        boolean disable = false;
        if (!skip) {
            try {
                List<SourceItem> items;
                if (p.spec().action() == Action.NOTE) {
                    items = List.of(new SourceItem(key, p.spec().argument()));
                } else {
                    permitSource(p.owner(), p.spec());
                    SourceBatch batch = source.read(p.owner(), p.spec().argument(), p.cursor(), BATCH);
                    permitSource(p.owner(), p.spec());
                    cursor = batch.nextCursor();
                    items = batch.items();
                }
                Set<String> seen = new HashSet<>();
                changed.inbox().stream().filter(e -> e.planId().equals(p.id())).forEach(e -> seen.add(e.item().reference()));
                for (SourceItem item : items) if (seen.add(item.reference()))
                    changed.inbox().add(new Entry(UUID.randomUUID().toString(), p.id(), p.owner(), item));
                trim(changed.inbox(), INBOX);
            } catch (SecurityException e) {
                disable = true;
                status = "приостановлен (источник недоступен)";
            } catch (IOException | RuntimeException e) {
                status = "ошибка источника";
            }
        }
        changed.plans().put(p.id(), new Plan(p.id(), p.owner(), p.spec(), next, cursor, !disable));
        changed.runs().add(new Receipt(p.id(), key, status, clock.instant().toString()));
        trim(changed.runs(), RECORDS);
        persist(changed);
        return status;
    }

    private Plan owned(String actor, String id) {
        requireId(id);
        Plan p = state.plans().get(id);
        if (p == null || !p.owner().equals(actor)) throw new SecurityException();
        return p;
    }

    private void permitSource(String actor, Spec spec) {
        if (spec.action() == Action.SOURCE && !source.mayRead(actor, spec.argument())) throw new SecurityException();
    }

    private State load() throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return new State();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 2_000_000) throw new IOException("Неверное хранилище.");
        State s = JSON.fromJson(Files.readString(file), State.class);
        if (s == null || s.version() != 1 || s.drafts().size() > PLANS || s.plans().size() > PLANS
                || s.runs().size() > RECORDS || s.inbox().size() > INBOX) throw new IOException("Неверная версия или объём хранилища.");
        s.plans().forEach((id, p) -> {
            requireId(id); requireId(p.owner()); Objects.requireNonNull(p.spec()); Objects.requireNonNull(p.cursor());
            if (!id.equals(p.id())) throw new IllegalArgumentException();
            if (p.next() != null) Instant.parse(p.next());
        });
        s.drafts().forEach((id, d) -> {
            requireId(id); requireId(d.owner()); Objects.requireNonNull(d.spec()); Instant.parse(d.expires());
            if (!id.equals(d.id())) throw new IllegalArgumentException();
        });
        s.runs().forEach(r -> {
            if (!s.plans().containsKey(r.planId())) throw new IllegalArgumentException();
            Objects.requireNonNull(r.key()); Objects.requireNonNull(r.status()); Instant.parse(r.at());
        });
        s.inbox().forEach(e -> {
            Plan p = s.plans().get(e.planId());
            if (p == null || !p.owner().equals(e.owner())) throw new IllegalArgumentException();
            requireId(e.id()); Objects.requireNonNull(e.item());
        });
        return s.copy();
    }

    private void persist(State replacement) throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), "workflow-", ".tmp");
        try {
            byte[] data = JSON.toJson(replacement).getBytes(StandardCharsets.UTF_8);
            try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) out.write(buffer);
                out.force(true);
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            state = replacement;
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* Stale temp is never loaded. */ }
        }
    }

    static Spec parse(String raw) {
        String[] parts = raw.split("\\s+", 2);
        if (parts.length != 2) throw new IllegalArgumentException();
        Trigger trigger = Trigger.valueOf(parts[0].toUpperCase(Locale.ROOT));
        if (trigger == Trigger.MANUAL) return parseAction(trigger, null, null, parts[1]);
        String[] scheduled = parts[1].split("\\s+", 3);
        if (scheduled.length != 3) throw new IllegalArgumentException();
        return parseAction(trigger, scheduled[0], scheduled[1], scheduled[2]);
    }

    private static Spec parseAction(Trigger trigger, String time, String zone, String raw) {
        String[] args = raw.split("\\s+", 2);
        if (args.length != 2) throw new IllegalArgumentException();
        return new Spec(trigger, time, zone, Action.valueOf(args[0].toUpperCase(Locale.ROOT)), args[1].strip());
    }

    static Optional<Instant> next(Spec spec, Instant now) {
        if (spec.trigger() == Trigger.MANUAL) return Optional.empty();
        ZoneId zone = ZoneId.of(spec.zone());
        if (spec.trigger() == Trigger.ONCE)
            return resolve(LocalDateTime.parse(spec.localTime()), zone).filter(i -> i.isAfter(now));
        LocalDate day = now.atZone(zone).toLocalDate();
        for (int i = 0; i < 4; i++) {
            Optional<Instant> t = resolve(day.plusDays(i).atTime(LocalTime.parse(spec.localTime())), zone).filter(x -> x.isAfter(now));
            if (t.isPresent()) return t;
        }
        return Optional.empty();
    }

    private static Optional<Instant> latest(Spec spec, Instant now) {
        if (spec.trigger() == Trigger.MANUAL) return Optional.empty();
        ZoneId zone = ZoneId.of(spec.zone());
        if (spec.trigger() == Trigger.ONCE)
            return resolve(LocalDateTime.parse(spec.localTime()), zone).filter(i -> !i.isAfter(now));
        LocalDate day = now.atZone(zone).toLocalDate();
        for (int i = 0; i < 4; i++) {
            Optional<Instant> t = resolve(day.minusDays(i).atTime(LocalTime.parse(spec.localTime())), zone).filter(x -> !x.isAfter(now));
            if (t.isPresent()) return t;
        }
        return Optional.empty();
    }

    private static Optional<Instant> resolve(LocalDateTime t, ZoneId zone) {
        var offsets = zone.getRules().getValidOffsets(t);
        return offsets.isEmpty() ? Optional.empty() : Optional.of(t.toInstant(offsets.getFirst()));
    }

    private static void requireId(String id) { if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException(); }
    private void requireOpen() { if (closed) throw new IllegalStateException("Хранилище закрыто."); }
    private static void trim(List<?> list, int limit) { if (list.size() > limit) list.subList(0, list.size() - limit).clear(); }

    @Override public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            try { lock.release(); } finally { lockChannel.close(); }
        }
    }
}
