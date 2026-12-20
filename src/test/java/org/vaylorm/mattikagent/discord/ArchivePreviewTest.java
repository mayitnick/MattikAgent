package org.vaylorm.mattikagent.discord;

import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.llm.LLMResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ArchivePreviewTest {
    @Test
    void uploadedZipIsReadOnDiskAndRemovedBeforeCallingModel() throws Exception {
        byte[] zip = zip(List.of(
                new Entry("notes/a.txt", "a"),
                new Entry("notes/b.txt", "b"),
                new Entry("notes/c.txt", "c"),
                new Entry("notes/d.txt", "d"),
                new Entry("server/config.yml", "view-distance: 6"),
                new Entry("binary.dat", "NOT_A_TEXT_PREVIEW")
        ));
        var staged = new AtomicReference<Path>();
        var app = new AttachmentReview((uri, limit, destination) -> {
            assertFalse(destination.getFileName().toString().contains("server-backup"));
            staged.set(destination);
            Files.write(destination, zip);
        }, (messages, cancelled) -> {
            assertNotNull(staged.get());
            assertFalse(Files.exists(staged.get().getParent()));
            String context = messages.get(1).getAsJsonObject().get("content").getAsString();
            assertTrue(context.startsWith("Что в config.yml?"));
            assertTrue(context.contains("view-distance: 6"));
            assertTrue(context.contains("binary.dat"));
            assertFalse(context.contains("NOT_A_TEXT_PREVIEW"));
            return new LLMResponse("Дальность: 6.", List.of(), null);
        });
        String answer = app.submit("channel", "Что в config.yml?", List.of(upload("server-backup.zip", zip.length)))
                .get(5, TimeUnit.SECONDS).content();
        assertTrue(answer.startsWith("Дальность: 6."));
        assertTrue(answer.contains("прочитано текстовых записей: 4"));
    }

    @Test
    void attachedJarWithoutCaptionIsListedAsDataOnly() throws Exception {
        byte[] jar = zip(List.of(new Entry("plugin.yml", "name: Example"), new Entry("Example.class", "not read")));
        var app = new AttachmentReview((uri, limit, destination) -> Files.write(destination, jar), (messages, cancelled) -> {
            String context = messages.get(1).getAsJsonObject().get("content").getAsString();
            assertTrue(context.startsWith("Кратко опиши"));
            assertTrue(context.contains("name: Example"));
            assertTrue(context.contains("Example.class"));
            assertFalse(context.contains("not read"));
            return new LLMResponse("Внутри манифест и класс.", List.of(), null);
        });
        assertTrue(app.submit("channel", "", List.of(upload("sample.jar", jar.length)))
                .get(5, TimeUnit.SECONDS).content().startsWith("Внутри манифест и класс."));
    }

    @Test
    void largerArchivesHaveBoundedListingAndTextPreview() throws Exception {
        List<Entry> entries = new ArrayList<>();
        entries.add(new Entry("too-long.txt", "x".repeat(66_000) + "OMIT_OVERSIZE"));
        entries.add(new Entry("long.txt", "y".repeat(3_000) + "OMIT_TAIL"));
        for (int i = 0; i < 160; i++) entries.add(new Entry("file" + i + ".dat", ""));
        Path archive = Files.createTempFile("archive-preview-test", ".zip");
        try {
            Files.write(archive, zip(entries));
            var preview = ArchivePreview.read(archive, "", name -> name.endsWith(".txt"));
            assertEquals(162, preview.total());
            assertEquals(60, preview.listed());
            assertEquals(1, preview.read());
            assertFalse(preview.text().contains("OMIT_OVERSIZE"));
            assertFalse(preview.text().contains("OMIT_TAIL"));
            assertTrue(preview.text().contains("только начало"));
        } finally {
            Files.deleteIfExists(archive);
        }
    }

    @Test
    void invalidZipReportsFailureAndCleansTemporaryFile() throws Exception {
        var staged = new AtomicReference<Path>();
        var app = new AttachmentReview((uri, limit, destination) -> {
            staged.set(destination);
            Files.write(destination, new byte[] {1, 2, 3});
        }, (messages, cancelled) -> fail("invalid ZIP should not reach model"));
        var result = app.submit("channel", "", List.of(upload("invalid.zip", 3))).get(5, TimeUnit.SECONDS);
        assertTrue(result.content().contains("не удалось"));
        assertNotNull(staged.get());
        assertFalse(Files.exists(staged.get().getParent()));
    }

    @Test
    void refusesOversizedArchivesBeforeDownloading() throws Exception {
        var app = new AttachmentReview((uri, limit, destination) -> fail("downloaded oversized archive"),
                (messages, cancelled) -> fail("called model with no valid file"));
        var result = app.submit("channel", "", List.of(upload("too-large.zip", 13L * 1024 * 1024)))
                .get(5, TimeUnit.SECONDS);
        assertTrue(result.content().contains("превышен лимит размера"));
    }

    private record Entry(String name, String content) {}

    private static byte[] zip(List<Entry> entries) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (Entry entry : entries) {
                zip.putNextEntry(new ZipEntry(entry.name));
                zip.write(entry.content.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static AttachmentReview.File upload(String name, long size) {
        return new AttachmentReview.File(name, "https://cdn.discordapp.com/attachments/11/22/" + name, size);
    }
}
