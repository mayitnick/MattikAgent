package org.vaylorm.mattikagent.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable task state under engine-owned project-context (outside generic tool access).
 * A pre-dispatch marker is forced to disk before any tool group may execute. If it survives
 * an interrupted batch, external outcomes are uncertain and this task cannot be auto-resumed.
 */
final class TaskCheckpointStore {
    private static final Gson JSON = new Gson();
    private static final int SCHEMA = 1;
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private final Path directory;
    private final long maxBytes;

    record Evidence(String tool, JsonObject arguments, JsonObject result, boolean success) {}
    record Checkpoint(int schema, String id, String sessionId, String actorKey, String acceptedAt,
                      String sourceMessageId, String userQuery, JsonObject originalUserMessage,
                      JsonObject goal, JsonArray messages, List<Evidence> evidence,
                      List<ActionStep> steps, List<ProjectContextLedger.Receipt> receipts,
                      boolean inFlight, long savedAt, java.util.Set<String> optionalTools, int lastReplanIndex, String stopReason, String pauseReason) {
        static Checkpoint create(String id, String sessionId, DialogueTurn turn, String userQuery,
                                 JsonObject originalUserMessage, JsonObject goal, JsonArray messages,
                                 List<Evidence> evidence, List<ActionStep> steps,
                                 List<ProjectContextLedger.Receipt> receipts, boolean inFlight) {
            return create(id,sessionId,turn,userQuery,originalUserMessage,goal,messages,evidence,steps,receipts,inFlight,java.util.Set.of(),-1,null);
        }
        static Checkpoint create(String id, String sessionId, DialogueTurn turn, String userQuery,
                                 JsonObject originalUserMessage, JsonObject goal, JsonArray messages,
                                 List<Evidence> evidence, List<ActionStep> steps,
                                 List<ProjectContextLedger.Receipt> receipts, boolean inFlight,
                                 java.util.Set<String> optionalTools, int lastReplanIndex, String stopReason) {
            return create(id,sessionId,turn,userQuery,originalUserMessage,goal,messages,evidence,steps,receipts,inFlight,
                    optionalTools,lastReplanIndex,stopReason,null);
        }
        static Checkpoint create(String id, String sessionId, DialogueTurn turn, String userQuery,
                                 JsonObject originalUserMessage, JsonObject goal, JsonArray messages,
                                 List<Evidence> evidence, List<ActionStep> steps,
                                 List<ProjectContextLedger.Receipt> receipts, boolean inFlight,
                                 java.util.Set<String> optionalTools, int lastReplanIndex, String stopReason, String pauseReason) {
            return new Checkpoint(SCHEMA, id, sessionId, turn.actorKey(), turn.acceptedAt().toString(),
                    turn.sourceMessageId(), userQuery, originalUserMessage.deepCopy(), goal.deepCopy(),
                    messages.deepCopy(), List.copyOf(evidence), List.copyOf(steps), List.copyOf(receipts),
                    inFlight, System.currentTimeMillis(), java.util.Set.copyOf(optionalTools),lastReplanIndex,stopReason,pauseReason);
        }
        boolean ownedBy(String session, String actor) {
            return sessionId.equals(session) && actorKey.equals(actor == null ? "" : actor);
        }
    }

    TaskCheckpointStore(Path serverRoot) { this(serverRoot, MAX_BYTES); }

    TaskCheckpointStore(Path serverRoot, long maxBytes) {
        directory = serverRoot.resolve("plugins/MattikAgent/project-context/tasks");
        this.maxBytes = maxBytes;
    }

    synchronized void save(Checkpoint checkpoint) throws IOException {
        Path target = path(checkpoint.id());
        Files.createDirectories(directory);
        byte[] content = JSON.toJson(checkpoint).getBytes(StandardCharsets.UTF_8);
        if (content.length > maxBytes) throw new IOException("Task checkpoint exceeds local storage budget");
        Path temp = Files.createTempFile(directory, ".task-", ".tmp");
        try {
            try (var channel = java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var bytes = java.nio.ByteBuffer.wrap(content);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temp); }
    }

    synchronized Optional<Checkpoint> load(String id) {
        try {
            Path file = path(id);
            if (!Files.isRegularFile(file) || Files.size(file) > maxBytes) return Optional.empty();
            Checkpoint value = JSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Checkpoint.class);
            if (value == null || value.schema() != SCHEMA || !id.equals(value.id()) || value.sessionId() == null
                    || value.actorKey() == null || value.userQuery() == null || value.acceptedAt() == null
                    || value.originalUserMessage() == null || value.goal() == null || value.messages() == null
                    || value.evidence() == null || value.steps() == null || value.receipts() == null) return Optional.empty();
            return Optional.of(value);
        } catch (IOException | RuntimeException e) { return Optional.empty(); }
    }

    synchronized Optional<Checkpoint> latest(String sessionId, String actorKey) {
        return list(sessionId).stream().filter(c -> c.ownedBy(sessionId, actorKey))
                .max(Comparator.comparingLong(Checkpoint::savedAt));
    }

    synchronized void remove(String id) throws IOException { Files.deleteIfExists(path(id)); }
    synchronized void clearSession(String sessionId) {
        for (Checkpoint c : list(sessionId)) {
            try { remove(c.id()); } catch (IOException ignored) { }
        }
    }

    private List<Checkpoint> list(String sessionId) {
        List<Checkpoint> result = new ArrayList<>();
        if (!Files.isDirectory(directory)) return result;
        try (var files = Files.newDirectoryStream(directory, "*.json")) {
            for (Path file : files) {
                String filename = file.getFileName().toString();
                load(filename.substring(0, filename.length()-5)).filter(c -> c.sessionId().equals(sessionId)).ifPresent(result::add);
            }
        } catch (IOException ignored) { }
        return result;
    }

    private Path path(String id) {
        String canonical = UUID.fromString(id).toString();
        if (!canonical.equals(id)) throw new IllegalArgumentException("Invalid task identifier");
        return directory.resolve(canonical + ".json");
    }
}
