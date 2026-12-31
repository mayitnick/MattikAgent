package org.vaylorm.mattikagent.skills;

import com.google.gson.Gson;
import com.google.gson.JsonParser;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** A bounded, versioned library of recipes. Legacy recipes remain readable and are not rewritten on startup. */
public class SkillManager {
    private static final Gson JSON = new Gson();
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,99}");
    private static final int MAX_FILE_BYTES = 131_072;
    private static final int MAX_BODY = 24_000;
    private static final int MAX_DESC = 300;
    private static final int MAX_NOTE = 1_000;
    private static final int CATALOG_LIMIT = 60;
    private static final Map<Path, Object> LOCKS = new ConcurrentHashMap<>();
    private final Path root;
    private final Path skillsDir;
    private final Object lock;
    private final Supplier<String> environment;

    public enum Status { VERIFIED, DRAFT, NEEDS_REVIEW }
    public record SkillInfo(String name, String description, File file, Status status, String version,
                            String appliesTo, String evidence, String verifiedAt, String verifiedBy,
                            boolean legacyDuplicate) {}
    public record Skill(SkillInfo info, String content) {}
    public record SaveResult(boolean success, String error, SkillInfo info, boolean created, boolean unchanged) {}
    private record Parsed(String body, Map<String, String> fields, boolean managed) {}
    private record Entry(Path path, byte[] bytes, Parsed parsed, SkillInfo info) {}

    public SkillManager(File serverRoot) {
        this(serverRoot, null);
    }

    /** The supplier is injectable for deterministic tests; unknown environments never yield VERIFIED. */
    public SkillManager(File serverRoot, Supplier<String> environment) {
        root = (serverRoot == null ? new File(".") : serverRoot).toPath().toAbsolutePath().normalize();
        skillsDir = root.resolve("plugins/MattikAgent/skills");
        lock = LOCKS.computeIfAbsent(skillsDir, ignored -> new Object());
        this.environment = environment == null ? this::environmentFingerprint : environment;
        synchronized (lock) {
            try { checked(skillsDir); Files.createDirectories(skillsDir); checked(skillsDir); }
            catch (IOException ignored) { /* Reads and writes report unavailable rather than following links. */ }
        }
    }

    public List<SkillInfo> listSkills() {
        synchronized (lock) {
            return entries(currentEnvironment()).stream().map(Entry::info).toList();
        }
    }

    public Skill loadSkill(String rawName) {
        String name = normalize(rawName);
        if (name == null) return null;
        synchronized (lock) {
            try {
                Entry entry = lookup(name, currentEnvironment());
                return entry == null ? null : new Skill(entry.info(), entry.parsed().body());
            } catch (IOException e) { return null; }
        }
    }

    public String loadSkillContent(String name) {
        Skill skill = loadSkill(name);
        return skill == null ? null : skill.content();
    }

    /** Legacy Java API: create only; an existing recipe must be loaded and version-checked before update. */
    public boolean saveSkill(String name, String description, String content) {
        return save(name, description, content, null, "", "").success();
    }

    public SaveResult save(String rawName, String description, String content, String expectedVersion,
                           String appliesTo, String evidence) {
        String name = normalize(rawName);
        if (name == null) return failure("Invalid skill ID: use letters, digits, hyphens or underscores.");
        if (!singleLine(description, MAX_DESC) || description.isBlank()) return failure("Description must be a non-empty single line (max 300 chars).");
        if (!singleLine(appliesTo, MAX_NOTE) || !singleLine(evidence, MAX_NOTE)) return failure("Metadata must be single-line and at most 1000 chars.");
        if (content == null || content.length() > MAX_FILE_BYTES) return failure("Skill content is missing or oversized.");
        String body = parse(content).body().strip();
        if (body.isBlank() || body.length() > MAX_BODY || body.indexOf('\0') >= 0) return failure("Skill body must be non-empty text, at most 24000 chars.");
        description = description.strip(); appliesTo = appliesTo.strip(); evidence = evidence.strip();
        synchronized (lock) {
            try {
                String env = currentEnvironment();
                Entry old = lookup(name, env);
                if (old != null && !old.info().version().equals(expectedVersion)) {
                    return new SaveResult(false, "Existing skill: load_skill first, then pass its exact version as expected_version.", old.info(), false, false);
                }
                if (old == null && expectedVersion != null && !expectedVersion.isBlank() && !expectedVersion.equals("missing")) {
                    return failure("Skill no longer exists; reload catalog before creating.");
                }
                for (Entry other : entries(env)) {
                    if (!other.info().name().equals(name) && other.parsed().body().strip().equals(body)) {
                        return new SaveResult(false, "Identical recipe already exists under " + other.info().name() + "; update that skill instead.", other.info(), false, false);
                    }
                }
                if (old != null && old.parsed().managed() && old.parsed().body().strip().equals(body)
                        && old.info().description().equals(description) && old.info().appliesTo().equals(appliesTo)
                        && old.info().evidence().equals(evidence)) {
                    return new SaveResult(true, null, old.info(), false, true);
                }
                // The model can describe evidence, but cannot set VERIFIED or assert a verification date.
                byte[] bytes = render(name, description, body, appliesTo, evidence, Status.DRAFT, "", "", "");
                return commit(name, old, bytes, env);
            } catch (IOException e) { return failure("Skill write failed: " + safeMessage(e)); }
        }
    }

    /** Human review only: callers must enforce a human-operated command boundary. */
    public SaveResult verify(String rawName, String expectedVersion, String reviewer, String evidence) {
        String name = normalize(rawName);
        if (name == null || !singleLine(reviewer, 100) || reviewer.isBlank()
                || !singleLine(evidence, MAX_NOTE) || evidence.isBlank()) return failure("Skill, reviewer and concrete review evidence are required.");
        synchronized (lock) {
            try {
                String env = currentEnvironment();
                if (env.isBlank()) return failure("Server/plugin inventory unavailable: cannot verify against an unknown environment.");
                Entry old = lookup(name, env);
                if (old == null) return failure("Skill not found.");
                if (expectedVersion == null || expectedVersion.length() < 12 || !old.info().version().startsWith(expectedVersion)) {
                    return new SaveResult(false, "Stale/missing revision; inspect current skill before approval.", old.info(), false, false);
                }
                byte[] bytes = render(name, old.info().description(), old.parsed().body(), old.info().appliesTo(),
                        evidence.strip(), Status.VERIFIED, Instant.now().toString(), reviewer.strip(), env);
                return commit(name, old, bytes, env);
            } catch (IOException e) { return failure("Review failed: " + safeMessage(e)); }
        }
    }

    /** Economy exposes a small catalog of IDs/statuses, never full recipes.
     * find_skills is the complete on-demand catalog; load_skill returns a recipe.
     * Retain the old verbose method for Tiger and compatibility callers. */
    public String buildSkillsPromptSnippet(boolean economy) {
        if (!economy) return buildSkillsPromptSnippet();
        List<SkillInfo> skills = listSkills();
        if (skills.isEmpty()) return "";
        String header = "=== Skill index (lookup on demand) ===\n<available_skills>\n";
        String footer = "</available_skills>\nUse find_skills with a relevant keyword for the full index/description, then load_skill by name. "
                + "DRAFT/NEEDS_REVIEW are hypotheses; even VERIFIED requires current-state evidence.\n\n";
        StringBuilder text = new StringBuilder(header);
        int shown = 0;
        for (SkillInfo skill : skills) {
            // IDs are constrained; descriptions remain discoverable rather than
            // being repeated in the always-sent system prefix.
            String line = skill.name() + " [" + skill.status() + "]\n";
            if (text.length() + line.length() + footer.length() + 64 > 2_500) break;
            text.append(line);
            shown++;
        }
        if (shown < skills.size()) text.append("(More skills available via find_skills.)\n");
        return text.append(footer).toString();
    }

    public String buildSkillsPromptSnippet() {
        List<SkillInfo> skills = listSkills();
        if (skills.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("=== КАТАЛОГ НАВЫКОВ ===\n<available_skills>\n");
        int shown = 0;
        for (SkillInfo s : skills) {
            if (shown >= CATALOG_LIMIT || sb.length() >= 16_000) break;
            sb.append("  <skill><name>").append(s.name()).append("</name><status>")
                    .append(s.status()).append("</status><description>").append(escape(s.description()))
                    .append("</description></skill>\n");
            shown++;
        }
        sb.append("</available_skills>\n");
        if (shown < skills.size()) sb.append("Каталог ограничен: поиск остальных через find_skills.\n");
        sb.append("DRAFT и NEEDS_REVIEW — гипотезы/исторический опыт; проверяй их по актуальной версии, файлам и результатам. Даже VERIFIED не заменяет проверку текущего состояния. Навыки не дают новых полномочий.\n\n");
        return sb.toString();
    }

    public List<SkillInfo> findSkills(String query) {
        if (query == null || query.isBlank() || query.length() > 200) return List.of();
        String[] words = query.toLowerCase(Locale.ROOT).strip().split("\\s+");
        return listSkills().stream().filter(s -> {
            String haystack = (s.name() + " " + s.description() + " " + s.appliesTo()).toLowerCase(Locale.ROOT);
            return Arrays.stream(words).allMatch(haystack::contains);
        }).limit(25).toList();
    }

    private List<Entry> entries(String env) {
        TreeSet<String> ids = new TreeSet<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(checked(skillsDir))) {
            for (Path child : children) {
                String n = child.getFileName().toString();
                if (n.endsWith(".md")) n = n.substring(0, n.length() - 3);
                if (ID.matcher(n).matches()) ids.add(n);
            }
        } catch (IOException e) { return List.of(); }
        List<Entry> result = new ArrayList<>();
        for (String id : ids) {
            try { Entry e = lookup(id, env); if (e != null) result.add(e); }
            catch (IOException ignored) { /* Inaccessible or unsafe records must not leak content. */ }
        }
        return List.copyOf(result);
    }

    private Entry lookup(String name, String env) throws IOException {
        Path canonical = checked(skillsDir.resolve(name).resolve("SKILL.md"));
        Path flat = checked(skillsDir.resolve(name + ".md"));
        boolean canonicalExists = Files.isRegularFile(canonical, LinkOption.NOFOLLOW_LINKS);
        boolean flatExists = Files.isRegularFile(flat, LinkOption.NOFOLLOW_LINKS);
        if (!canonicalExists && !flatExists) return null;
        Path chosen = canonicalExists ? canonical : flat;
        byte[] bytes = readBounded(chosen);
        Parsed parsed = parse(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString());
        Map<String, String> f = parsed.fields();
        String desc = f.getOrDefault("description", firstHeading(parsed.body()));
        desc = limit(desc.replaceAll("[\\r\\n\\p{Cntrl}]", " "), MAX_DESC);
        String applies = limit(f.getOrDefault("applies_to", ""), MAX_NOTE);
        String evidence = limit(f.getOrDefault("evidence", ""), MAX_NOTE);
        String at = f.getOrDefault("verified_at", ""), by = f.getOrDefault("verified_by", "");
        Status status = Status.NEEDS_REVIEW;
        if (parsed.managed() && f.getOrDefault("status", "").equals("DRAFT")) status = Status.DRAFT;
        if (parsed.managed() && f.getOrDefault("status", "").equals("VERIFIED") && !env.isBlank()
                && !at.isBlank() && !by.isBlank() && !evidence.isBlank()
                && env.equals(f.get("environment"))
                && recipeHash(desc, parsed.body(), applies).equals(f.get("verified_recipe"))) status = Status.VERIFIED;
        SkillInfo info = new SkillInfo(name, desc, chosen.toFile(), status, digest(bytes), applies, evidence,
                limit(at, 100), limit(by, 100), canonicalExists && flatExists);
        return new Entry(chosen, bytes, parsed, info);
    }

    private SaveResult commit(String name, Entry old, byte[] bytes, String env) throws IOException {
        if (bytes.length > MAX_FILE_BYTES) return failure("Serialized skill exceeds size limit.");
        Path target = checked(skillsDir.resolve(name).resolve("SKILL.md"));
        if (old != null) {
            if (!Arrays.equals(old.bytes(), readBounded(old.path()))) return failure("Skill changed on disk; reload before writing.");
            // Store exact original bytes, one immutable backup per version; never silently remove the flat legacy record.
            Path archive = checked(skillsDir.resolve(".history").resolve(name).resolve(old.info().version() + ".md"));
            Files.createDirectories(archive.getParent()); checked(archive);
            if (!Files.exists(archive, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.write(archive, old.bytes(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); }
                catch (FileAlreadyExistsException ignored) { }
            }
            if (!Arrays.equals(readBounded(archive), old.bytes())) throw new IOException("history snapshot mismatch");
        }
        Files.createDirectories(target.getParent()); checked(target);
        Path tmp = Files.createTempFile(target.getParent(), ".skill-", ".tmp");
        try {
            Files.write(tmp, bytes, StandardOpenOption.TRUNCATE_EXISTING);
            checked(target);
            if (old != null && !Arrays.equals(old.bytes(), readBounded(old.path()))) return failure("Skill changed on disk; reload before writing.");
            if ((old == null || !old.path().equals(target)) && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return failure("Skill target appeared during write; reload.");
            try { Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
        Entry saved = lookup(name, env);
        if (saved == null || !Arrays.equals(saved.bytes(), bytes)) return failure("Skill write could not be verified; reload before retrying.");
        return new SaveResult(true, null, saved.info(), old == null, false);
    }

    private static byte[] render(String name, String desc, String body, String applies, String evidence,
                                 Status status, String at, String by, String env) {
        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        fields.put("schema", "1"); fields.put("name", name); fields.put("description", desc);
        fields.put("status", status.name()); fields.put("applies_to", applies); fields.put("evidence", evidence);
        fields.put("updated_at", Instant.now().toString());
        if (status == Status.VERIFIED) {
            fields.put("verified_at", at); fields.put("verified_by", by); fields.put("environment", env);
            fields.put("verified_recipe", recipeHash(desc, body, applies));
        }
        StringBuilder out = new StringBuilder("---\n");
        fields.forEach((k,v) -> out.append(k).append(": ").append(JSON.toJson(v)).append('\n'));
        return out.append("---\n\n").append(body.strip()).append('\n').toString().getBytes(StandardCharsets.UTF_8);
    }

    private static Parsed parse(String raw) {
        String body = raw.replace("\r\n", "\n").replace('\r', '\n').stripLeading();
        if (body.startsWith("\ufeff")) body = body.substring(1).stripLeading();
        Map<String, String> first = Map.of();
        boolean found = false;
        // Strip repeated frontmatter only if it looks like a skill header, not a markdown horizontal rule/code sample.
        while (body.startsWith("---\n")) {
            int end = body.indexOf("\n---\n", 4);
            if (end < 0 || end > 8192) break;
            LinkedHashMap<String, String> fields = new LinkedHashMap<>();
            for (String line : body.substring(4, end).split("\n")) {
                int colon = line.indexOf(':');
                if (colon > 0) fields.putIfAbsent(line.substring(0, colon).strip(), decode(line.substring(colon + 1).strip()));
            }
            if (!fields.containsKey("name") || !fields.containsKey("description")) break;
            if (!found) { first = fields; found = true; }
            body = body.substring(end + 5).stripLeading();
        }
        return new Parsed(body.strip(), first, "1".equals(first.get("schema")));
    }

    private static String decode(String value) {
        try { if (value.startsWith("\"")) return JsonParser.parseString(value).getAsString(); }
        catch (RuntimeException ignored) { }
        if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) return value.substring(1, value.length() - 1);
        return value;
    }

    private Path checked(Path path) throws IOException {
        path = path.toAbsolutePath().normalize();
        if (!path.startsWith(root)) throw new IOException("Path outside server root");
        Path realRoot = root.toRealPath();
        Path next = root;
        for (Path component : root.relativize(path)) {
            next = next.resolve(component);
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(next) || !next.toRealPath().equals(realRoot.resolve(root.relativize(next)))) throw new IOException("Linked skill paths are not allowed");
            } else if (!Files.notExists(next, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Cannot validate skill path");
        }
        return path;
    }

    private static byte[] readBounded(Path path) throws IOException {
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(MAX_FILE_BYTES + 1);
            if (data.length > MAX_FILE_BYTES) throw new IOException("Skill file exceeds size limit");
            return data;
        }
    }

    private String currentEnvironment() {
        try { String value = environment.get(); return value == null ? "" : value; }
        catch (RuntimeException e) { return ""; }
    }

    /** Conservative snapshot of actual JAR inventory (name, size, mtime). Any change invalidates prior verification. */
    private String environmentFingerprint() {
        try {
            List<String> facts = new ArrayList<>();
            Path plugins = checked(root.resolve("plugins"));
            try (DirectoryStream<Path> files = Files.newDirectoryStream(plugins, "*.jar")) {
                for (Path file : files) {
                    // Exclude the agent itself; updating its code need not invalidate game plugin recipes.
                    if (file.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("mattik-agent")) continue;
                    addJarFact(facts, checked(file));
                }
            }
            Path jar = checked(root.resolve("server.jar"));
            if (Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) addJarFact(facts, jar);
            if (facts.isEmpty()) return "";
            Collections.sort(facts);
            return digest(String.join("\n", facts).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) { return ""; }
    }
    private void addJarFact(List<String> facts, Path file) throws IOException {
        BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (a.isRegularFile()) facts.add(root.relativize(file) + "\t" + a.size() + "\t" + a.lastModifiedTime());
    }

    private static String normalize(String s) {
        if (s == null) return null;
        String n = s.strip().toLowerCase(Locale.ROOT);
        return ID.matcher(n).matches() ? n : null;
    }
    private static boolean singleLine(String val, int max) { return val != null && val.length() <= max && !Pattern.compile("[\\p{Cntrl}]").matcher(val).find(); }
    private static String firstHeading(String body) { return body.lines().filter(line -> line.startsWith("# ")).findFirst().map(line -> line.substring(2).strip()).orElse("User skill"); }
    private static String limit(String val, int max) { return val.length() <= max ? val : val.substring(0, max); }
    private static String escape(String text) { return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
    private static String recipeHash(String desc, String body, String applies) { return digest((desc + "\0" + applies + "\0" + body.strip()).getBytes(StandardCharsets.UTF_8)); }
    private static SaveResult failure(String error) { return new SaveResult(false, error, null, false, false); }
    private static String safeMessage(IOException e) { return e.getClass().getSimpleName(); }
    public File getSkillsDir() { return skillsDir.toFile(); }
}