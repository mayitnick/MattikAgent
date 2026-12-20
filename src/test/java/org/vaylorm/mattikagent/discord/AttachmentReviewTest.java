package org.vaylorm.mattikagent.discord;

import com.google.gson.JsonArray;
import org.junit.jupiter.api.Test;
import org.vaylorm.mattikagent.llm.LLMResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AttachmentReviewTest {
    private static final String CDN = "https://cdn.discordapp.com/attachments/123/456/";
    private static final String PNG64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0yQAAAAASUVORK5CYII=";

    @Test
    void uploadWithoutCaptionSendsRealImageBytesAndAccountsForTokens() throws Exception {
        var sent = new AtomicReference<JsonArray>();
        var app = new AttachmentReview((uri, limit) -> Base64.getDecoder().decode(PNG64), (messages, cancelled) -> {
            sent.set(messages);
            return new LLMResponse("Вижу изображение.", List.of(), null, 71, 12, 83);
        });
        var result = app.submit("channel", "", List.of(file("pixel.png", 68))).get(5, TimeUnit.SECONDS);
        assertEquals("Вижу изображение.", result.content());
        assertEquals(83, result.totalTokens());
        var parts = sent.get().get(1).getAsJsonObject().getAsJsonArray("content");
        assertTrue(parts.get(0).getAsJsonObject().get("text").getAsString().contains("опиши"));
        var image = parts.get(2).getAsJsonObject();
        assertEquals("image_url", image.get("type").getAsString());
        assertEquals("data:image/png;base64," + PNG64,
                image.getAsJsonObject("image_url").get("url").getAsString());
        assertFalse(sent.get().toString().contains("discordapp.com"));
    }

    @Test
    void captionAndLogTextReachModelTogetherWhileUnsupportedFileIsReported() throws Exception {
        var sent = new AtomicReference<JsonArray>();
        var app = new AttachmentReview((uri, limit) -> "WARN сервер недоступен".getBytes(StandardCharsets.UTF_8),
                (messages, cancelled) -> { sent.set(messages); return new LLMResponse("Проверь подключение.", List.of(), null); });
        var result = app.submit("channel", "Что в логах?", List.of(file("server.log", 40), file("backup.zip", 100)))
                .get(5, TimeUnit.SECONDS);
        String content = sent.get().get(1).getAsJsonObject().get("content").getAsString();
        assertTrue(content.startsWith("Что в логах?"));
        assertTrue(content.contains("WARN сервер недоступен"));
        assertTrue(result.content().contains("backup.zip (формат не поддерживается)"));
    }

    @Test
    void textWithoutCaptionAlsoReachesModelAndTruncationIsDisclosed() throws Exception {
        var app = new AttachmentReview((uri, limit) -> ("x".repeat(5000) + "not-sent").getBytes(StandardCharsets.UTF_8),
                (messages, cancelled) -> {
                    String content = messages.get(1).getAsJsonObject().get("content").getAsString();
                    assertTrue(content.contains("опиши"));
                    assertFalse(content.contains("not-sent"));
                    return new LLMResponse("Готово.", List.of(), null);
                });
        assertTrue(app.submit("channel", "", List.of(file("sample.txt", 5008))).get(5, TimeUnit.SECONDS)
                .content().contains("прочитано только начало"));
    }

    @Test
    void badImagesOversizedFilesAndNonDiscordUrlsNeverReachTheModel() throws Exception {
        var app = new AttachmentReview((uri, limit) -> new byte[] {1, 2, 3},
                (messages, cancelled) -> fail("model called for unreadable files"));
        var result = app.submit("channel", "Прочитай", List.of(file("fake.jpg", 3), file("large.txt", 200000),
                new AttachmentReview.File("foreign.txt", "https://example.com/attachments/1/2/file.txt", 4),
                file("extra.txt", 1))).get(5, TimeUnit.SECONDS);
        assertTrue(result.content().contains("не удалось прочитать вложения"));
        assertTrue(result.content().contains("превышен лимит размера"));
        assertTrue(result.content().contains("ещё 1"));
    }

    @Test
    void cdnValidationPreservesSignatureButRejectsOtherDestinations() {
        String signed = CDN + "note.txt?ex=123&is=456&hm=abc";
        assertEquals(signed, AttachmentReview.discordUrl(signed).toString());
        for (String bad : List.of("http://cdn.discordapp.com/attachments/1/2/x",
                "https://cdn.discordapp.com.evil.example/attachments/1/2/x",
                "https://cdn.discordapp.com@127.0.0.1/attachments/1/2/x",
                "https://cdn.discordapp.com:444/attachments/1/2/x",
                CDN + "%2fother", CDN + "x#fragment")) {
            assertThrows(IllegalArgumentException.class, () -> AttachmentReview.discordUrl(bad), bad);
        }
    }

    @Test
    void streamingBoundsHoldEvenWithoutContentLength() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        assertArrayEquals(new byte[8], AttachmentReview.readBounded(new ByteArrayInputStream(new byte[8]), 8, deadline));
        assertThrows(IOException.class,
                () -> AttachmentReview.readBounded(new ByteArrayInputStream(new byte[9]), 8, deadline));
        assertThrows(IOException.class,
                () -> AttachmentReview.readBounded(new ByteArrayInputStream(new byte[1]), 8, System.nanoTime()));
    }

    @Test
    void providerErrorsDoNotEchoAttachmentData() throws Exception {
        var app = new AttachmentReview((uri, limit) -> new byte[] {'a'}, (messages, cancelled) -> {
            throw new IOException("SECRET_PAYLOAD");
        });
        var result = app.submit("channel", "", List.of(file("a.txt", 1))).get(5, TimeUnit.SECONDS);
        assertTrue(result.content().contains("модель не смогла"));
        assertFalse(result.content().contains("SECRET_PAYLOAD"));
    }

    @Test
    void stopDuringDownloadIsScopedAndDoesNotCallModel() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var app = new AttachmentReview((uri, limit) -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return new byte[] {'a'};
        }, (messages, cancelled) -> fail("called after cancellation"));
        var future = app.submit("one", "", List.of(file("a.txt", 1)));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertFalse(app.stop("other"));
            assertTrue(app.stop("one"));
        } finally {
            release.countDown();
        }
        assertTrue(future.get(5, TimeUnit.SECONDS).content().contains("остановлено"));
        assertFalse(app.stop("one"));
    }

    private static AttachmentReview.File file(String name, long size) {
        return new AttachmentReview.File(name, CDN + name, size);
    }
}
