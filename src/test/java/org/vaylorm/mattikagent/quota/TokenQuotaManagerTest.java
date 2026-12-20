package org.vaylorm.mattikagent.quota;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vaylorm.mattikagent.config.AgentConfig;

import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class TokenQuotaManagerTest {

    @TempDir
    Path tempDir;

    private AgentConfig quotaConfig(long defaultLimit) {
        return AgentConfig.fromMap(Map.of(
                "quotas", Map.of(
                        "enabled", true,
                        "window_hours", 5,
                        "default_limit_tokens", defaultLimit
                )
        ));
    }

    @Test
    void резервацияБлокируетПараллельныеЗапросыСвышеЛимита() {
        AgentConfig config = quotaConfig(10000);
        TokenQuotaManager manager = new TokenQuotaManager(config, tempDir.toFile(), Logger.getAnonymousLogger());

        assertTrue(manager.checkQuota("user1", null).allowed());
        manager.reserve("user1", 8000);

        // Второй параллельный запрос видит уже зарезервированные токены
        assertTrue(manager.checkQuota("user1", null).allowed());
        manager.reserve("user1", 8000);

        // Суммарно 16000 > 10000 — новый запрос должен быть заблокирован
        assertFalse(manager.checkQuota("user1", null).allowed());

        // Освобождаем резерв — снова можно
        manager.releaseReservation("user1", 8000);
        assertTrue(manager.checkQuota("user1", null).allowed());
    }

    @Test
    void releaseНеУходитВМинус() {
        AgentConfig config = quotaConfig(10000);
        TokenQuotaManager manager = new TokenQuotaManager(config, tempDir.toFile(), Logger.getAnonymousLogger());
        manager.reserve("user2", 3000);
        manager.releaseReservation("user2", 5000);
        // После переосвобождения резерв не должен становиться отрицательным
        assertTrue(manager.checkQuota("user2", null).allowed());
    }
}
