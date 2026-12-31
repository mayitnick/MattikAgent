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
    @Test
    void finiteAllowanceReservedAtomicallyBetweenChannels() throws Exception {
        var manager=new TokenQuotaManager(quotaConfig(10000),tempDir.toFile(),Logger.getAnonymousLogger());
        manager.recordUsage("admin",2500);
        try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var latch=new java.util.concurrent.CountDownLatch(1);
            var first=executor.submit(()->{latch.await();return manager.reserveRun("admin",java.util.List.of());});
            var second=executor.submit(()->{latch.await();return manager.reserveRun("admin",java.util.List.of());});
            latch.countDown();
            var a=first.get();var b=second.get();
            assertNotEquals(a.quota().allowed(),b.quota().allowed());
            var allowed=a.quota().allowed()?a:b;
            var denied=a.quota().allowed()?b:a;
            assertEquals(7500,allowed.tokenAllowance());
            assertEquals(0,denied.tokenAllowance());
            assertTrue(denied.hasOutstandingReservation());
            var another=manager.reserveRun("another",java.util.List.of());
            assertEquals(10000,another.tokenAllowance());
            manager.settleRun(another,0);
            manager.settleRun(allowed,3000);
            manager.settleRun(allowed,3000); // stale duplicate callback is harmless
            manager.settleRun(denied,1000);  // denied admission not charged
        }
        assertEquals(5500,manager.checkQuota("admin",null).currentUsage());
    }

    @Test
    void resumeAfterNormalRestartChargesOnlyThisSlice() {
        var manager=new TokenQuotaManager(quotaConfig(10000),tempDir.toFile(),Logger.getAnonymousLogger());
        var first=manager.reserveRun("admin",null);
        manager.settleRun(first,3200); // pause/checkpoint persisted and settled
        var reloaded=new TokenQuotaManager(quotaConfig(10000),tempDir.toFile(),Logger.getAnonymousLogger());
        var resumed=reloaded.reserveRun("admin",null);
        assertEquals(6800,resumed.tokenAllowance());
        reloaded.settleRun(resumed,1500); // current run, not cumulative 4700
        assertEquals(4700,reloaded.checkQuota("admin",null).currentUsage());
        var cancelled=reloaded.reserveRun("admin",null);
        reloaded.settleRun(cancelled,0);
        assertEquals(4700,reloaded.checkQuota("admin",null).currentUsage());
    }

    @Test
    void roleUnlimitedPassesMinusOneAndDoesNotReserveFiniteAmount() {
        var cfg=AgentConfig.fromMap(Map.of("quotas",Map.of("enabled",true,"default_limit_tokens",1000,
                "custom_roles",Map.of("unlimited",-1L),"custom_users",Map.of("restricted",200L))));
        var manager=new TokenQuotaManager(cfg,tempDir.toFile(),Logger.getAnonymousLogger());
        var a=manager.reserveRun("admin",java.util.List.of("unlimited"));
        var b=manager.reserveRun("admin",java.util.List.of("unlimited"));
        assertTrue(a.quota().isUnlimited());
        assertEquals(-1,a.tokenAllowance());
        assertEquals(-1,b.tokenAllowance());
        manager.settleRun(a,20);
        manager.settleRun(b,30);
        assertEquals(50,manager.checkQuota("admin",java.util.List.of("unlimited")).currentUsage());
        var restricted=manager.reserveRun("restricted",java.util.List.of("unlimited"));
        assertEquals(200,restricted.tokenAllowance());
        manager.settleRun(restricted,0);
    }

}
