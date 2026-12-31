package org.vaylorm.mattikagent.tools.impl;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/** A bounded strict UTF-8 snapshot and best-effort optimistic atomic replacement. */
final class SafeTextFile {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Object[] LOCKS = new Object[128];
    static { Arrays.setAll(LOCKS, i -> new Object()); }
    private static final byte[] BOM = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};

    enum Ending { LF, CRLF, CR, MIXED, NONE }

    static final class FileFailure extends IOException {
        final String code;
        FileFailure(String code, String message) { super(message); this.code = code; }
    }

    record Snapshot(Path path, byte[] bytes, String text, boolean bom, Ending ending) {
        String version() { return digest(bytes); }
        String normalized() { return normalize(text); }
    }

    private SafeTextFile() {}

    static Path canonical(java.io.File file) throws IOException {
        return file.getCanonicalFile().toPath();
    }

    static Object lock(Path canonical) {
        // Bounded stripes: callers using aliases of a path share the same lock.
        String key = canonical.toAbsolutePath().normalize().toString();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            key = key.toLowerCase(Locale.ROOT);
        }
        return LOCKS[Math.floorMod(key.hashCode(), LOCKS.length)];
    }

    static Snapshot read(Path path) throws IOException {
        byte[] bytes = readBytes(path);
        boolean bom = bytes.length >= BOM.length && bytes[0] == BOM[0]
                && bytes[1] == BOM[1] && bytes[2] == BOM[2];
        String text;
        try {
            int skip = bom ? BOM.length : 0;
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip)).toString();
        } catch (CharacterCodingException e) {
            throw new FileFailure("INVALID_ENCODING", "File is not valid UTF-8. Refusing lossy decoding or rewriting; check and migrate its encoding first.");
        }
        checkText(text);
        return new Snapshot(path, bytes, text, bom, ending(text));
    }

    private static byte[] readBytes(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileFailure("NOT_REGULAR_FILE", "Expected a regular file, not a directory or link.");
        }
        try (var in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new FileFailure("FILE_TOO_LARGE", "Text file exceeds the 16 MiB safety cap.");
            return bytes;
        }
    }

    private static void checkText(String text) throws FileFailure {
        if (text.indexOf('\0') >= 0) {
            throw new FileFailure("INVALID_ENCODING", "File contains NUL characters (possibly UTF-16 or binary); refusing text mutation.");
        }
        // Other ISO control characters are inappropriate for text configs, except tabs,
        // form feed and the normal line endings. Avoid interpreting binary as text.
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c < 0x20 && c != '\t' && c != '\n' && c != '\r' && c != '\f') || c == 0x7f) {
                throw new FileFailure("INVALID_ENCODING", "Unsupported control characters in text file; refusing text mutation.");
            }
        }
    }

    static String normalize(String text) { return text.replace("\r\n", "\n").replace('\r', '\n'); }

    private static Ending ending(String text) {
        boolean crlf = false, lf = false, cr = false;
        for (int i=0; i<text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                if (i+1 < text.length() && text.charAt(i+1) == '\n') { crlf = true; i++; }
                else cr = true;
            } else if (c == '\n') lf = true;
        }
        if ((crlf ? 1 : 0) + (lf ? 1 : 0) + (cr ? 1 : 0) > 1) return Ending.MIXED;
        return crlf ? Ending.CRLF : lf ? Ending.LF : cr ? Ending.CR : Ending.NONE;
    }

    static void requireMutable(Snapshot snapshot) throws FileFailure {
        if (snapshot != null && snapshot.ending() == Ending.MIXED) {
            throw new FileFailure("MIXED_LINE_ENDINGS", "Existing file mixes line endings; refusing a rewrite that would change unrelated lines.");
        }
    }

    static byte[] encode(Snapshot existing, String text) throws IOException {
        requireMutable(existing);
        checkText(text);
        if (text.contains("[REDACTED]") || text.contains("[REDACTED_PASSWORD]")) {
            throw new FileFailure("REDACTED_CONTENT", "Refusing to write a redaction marker into a file. Use a targeted edit which does not replace masked secrets.");
        }
        Ending ending = existing != null ? existing.ending() : Ending.NONE;
        if (ending == Ending.CRLF) text = normalize(text).replace("\n", "\r\n");
        else if (ending == Ending.LF) text = normalize(text);
        else if (ending == Ending.CR) text = normalize(text).replace('\n', '\r');
        // Preserve the actual UTF-8 BOM for existing files, rather than duplicate it.
        boolean suppliedBom = text.startsWith("\uFEFF");
        boolean bom = existing == null ? suppliedBom : existing.bom();
        if (suppliedBom) text = text.substring(1);
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            if (encoded.remaining() + (bom ? BOM.length : 0) > MAX_BYTES) {
                throw new FileFailure("FILE_TOO_LARGE", "Result exceeds the 16 MiB safety cap.");
            }
            byte[] bytes = new byte[encoded.remaining() + (bom ? BOM.length : 0)];
            if (bom) System.arraycopy(BOM, 0, bytes, 0, BOM.length);
            encoded.get(bytes, bom ? BOM.length : 0, encoded.remaining());
            return bytes;
        } catch (CharacterCodingException e) {
            throw new FileFailure("INVALID_ENCODING", "Replacement contains invalid Unicode; no file changes were made.");
        }
    }

    static void checkExpected(JsonObject args, Snapshot existing) throws FileFailure {
        if (args.has("expected_version") && !args.get("expected_version").isJsonNull()) {
            String expected = args.get("expected_version").getAsString();
            String actual = existing == null ? "missing" : existing.version();
            if (!Objects.equals(expected, actual)) throw stale();
        }
    }

    private static FileFailure stale() {
        return new FileFailure("VERSION_CONFLICT", "File changed since the expected snapshot. Re-read it and reconsider the edit; no write performed.");
    }

    static void assertUnchanged(Path path, Snapshot expected) throws IOException {
        if (expected == null) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw stale();
        } else {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw stale();
            if (!Arrays.equals(expected.bytes(), readBytes(path))) throw stale();
        }
    }

    /** Atomic rename only; never fall back to a truncating or non-atomic write. */
    static void replace(Path path, Snapshot expected, byte[] bytes) throws IOException {
        assertUnchanged(path, expected);
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), ".mattik-", ".tmp");
        try {
            Files.write(temp, bytes, StandardOpenOption.TRUNCATE_EXISTING);
            if (expected != null && Files.getFileAttributeView(path, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
            }
            // Detect external changes occurring during temp preparation. Java has no
            // portable filesystem CAS: this is optimistic, not a transaction with
            // independent external writers, but our own mutations share the lock.
            assertUnchanged(path, expected);
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new FileFailure("ATOMIC_WRITE_UNSUPPORTED", "Filesystem does not support atomic replacement; original file left untouched.");
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static JsonObject error(String code, String message) {
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.addProperty("error_code", code);
        result.addProperty("error", message);
        return result;
    }

    static JsonObject error(FileFailure failure) { return error(failure.code, failure.getMessage()); }

    static String digest(byte[] bytes) {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
