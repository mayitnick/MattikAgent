package org.vaylorm.mattikagent.diagnostics;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class AgentDebugLoggerTest {

    @TempDir
    Path tempDir;

    @Test
    void архивируетПереполненныйЛогВПодпапкуGzip() throws Exception {
        Logger logger = Logger.getAnonymousLogger();
        // Порог 2048 байт для быстрого теста ротации
        AgentDebugLogger debugLogger = new AgentDebugLogger(tempDir.toFile(), null, logger, 2048L);

        for (int i = 0; i < 30; i++) {
            JsonObject data = new JsonObject();
            data.addProperty("index", i);
            data.addProperty("payload", "X".repeat(200));
            debugLogger.event("test.event", data);
        }

        debugLogger.close();

        File archiveDir = debugLogger.getArchiveDir();
        assertTrue(archiveDir.exists() && archiveDir.isDirectory());
        File[] archives = archiveDir.listFiles((dir, name) -> name.endsWith(".log.gz"));
        assertNotNull(archives);
        assertTrue(archives.length >= 1, "Должен появиться хотя бы один .log.gz архив");

        // Проверяем, что .log.gz валидно распаковывается и содержит JSONL-события
        try (GZIPInputStream gzis = new GZIPInputStream(new FileInputStream(archives[0]))) {
            String decompressed = new String(gzis.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(decompressed.contains("test.event") || decompressed.contains("logger.started"));
        }
    }
}
