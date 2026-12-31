package org.vaylorm.mattikagent.quota;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.vaylorm.mattikagent.config.AgentConfig;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Интеллектуальный менеджер тарифов и квот токенов (Sliding Window Quota).
 * Отслеживает расход токенов каждым пользователем в скользящем 5-часовом окне,
 * предотвращая спам шлюза и перерасход общего бюджета.
 */
public class TokenQuotaManager {

    public record UsageEntry(long timestamp, long tokens) {}

    public record QuotaCheckResult(
            boolean allowed,
            long currentUsage,
            long limit,
            long msUntilReset,
            long resetTimestamp
    ) {
        public boolean isUnlimited() {
            return limit < 0;
        }
    }

    /**
     * A lease for one Discord execution slice. Finite quotas reserve their entire
     * available allowance under the same lock as the check; unlimited is -1.
     * Settlement is idempotent and only records tokens used by this slice.
     */
    public static final class RunReservation {
        private final TokenQuotaManager manager;
        private final String userId;
        private final QuotaCheckResult quota;
        private final long allowance, reserved;
        private final boolean outstandingReservation;
        private boolean settled;
        private RunReservation(TokenQuotaManager manager,String userId,QuotaCheckResult quota,long allowance,long reserved,boolean outstandingReservation) {
            this.manager=manager;
            this.userId=userId;
            this.quota=quota;
            this.allowance=allowance;
            this.reserved=reserved;
            this.outstandingReservation=outstandingReservation;
        }
        public QuotaCheckResult quota(){return quota;}
        public long tokenAllowance(){return allowance;}
        public boolean hasOutstandingReservation(){return outstandingReservation;}
    }

    /** Atomic check + reserve, so requests in different channels cannot both
     * receive the same finite remaining allowance. Existing reservations are
     * reflected in quota.currentUsage(). */
    public synchronized RunReservation reserveRun(String userId,List<String> roles){
        if(userId==null||userId.isBlank())throw new IllegalArgumentException("userId required");
        QuotaCheckResult quota=checkQuota(userId,roles);
        boolean outstanding=reservedTokens.getOrDefault(userId,0L)>0;
        long allowance=quota.allowed()?(quota.isUnlimited()?-1:Math.max(0,quota.limit()-quota.currentUsage())):0;
        long reservation=Math.max(0,allowance);
        if(reservation>0)reserve(userId,reservation);
        return new RunReservation(this,userId,quota,allowance,reservation,outstanding);
    }

    /** Release the exact reservation and record actual provider usage atomically.
     * The engine measures usage after each response; one response can overshoot
     * the allowance. Process crashes before settlement remain outside this
     * in-memory reservation contract (normal completed/paused slices are persisted). */
    public synchronized void settleRun(RunReservation reservation,long actualTokens){
        if(reservation==null||reservation.manager!=this||reservation.settled)return;
        reservation.settled=true;
        releaseReservation(reservation.userId,reservation.reserved);
        if(reservation.quota.allowed())recordUsage(reservation.userId,Math.max(0,actualTokens));
    }

    private volatile AgentConfig config;
    private final Logger logger;
    private final File storageFile;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    // userId -> список записей об использовании токенов
    private final Map<String, List<UsageEntry>> userUsage = new ConcurrentHashMap<>();
    // userId -> зарезервированные токены ещё не завершившихся запросов (защита от гонки квот)
    private final Map<String, Long> reservedTokens = new ConcurrentHashMap<>();

    public TokenQuotaManager(AgentConfig config, File serverRoot, Logger logger) {
        this.config = config;
        this.logger = logger;
        File parentDir = new File(serverRoot != null ? serverRoot : new File("."), "plugins/MattikAgent");
        this.storageFile = new File(parentDir, "quotas.json");
        loadFromDisk();
    }

    public void updateConfig(AgentConfig newConfig) {
        this.config = newConfig;
    }

    public synchronized void resetAllQuotas() {
        userUsage.clear();
        saveToDisk();
        if (logger != null) {
            logger.info("[TokenQuotaManager] Все квоты токенов успешно сброшены.");
        }
    }

    public synchronized void resetUserQuota(String userId) {
        if (userId != null) {
            userUsage.remove(userId);
            saveToDisk();
        }
    }

    /**
     * Проверяет, укладывается ли пользователь в свою 5-часовую квоту токенов.
     */
    public synchronized QuotaCheckResult checkQuota(String userId, List<String> roleIds) {
        if (!config.isQuotasEnabled()) {
            return new QuotaCheckResult(true, 0, -1, 0, 0);
        }

        long now = System.currentTimeMillis();
        long windowMs = config.getQuotaWindowHours() * 3600_000L;
        long cutoff = now - windowMs;

        List<UsageEntry> entries = userUsage.computeIfAbsent(userId, k -> new ArrayList<>());
        // Удаляем записи за пределами скользящего окна
        entries.removeIf(e -> e.timestamp < cutoff);

        long currentUsage = 0;
        long earliestTimestamp = Long.MAX_VALUE;
        for (UsageEntry e : entries) {
            currentUsage += e.tokens;
            if (e.timestamp < earliestTimestamp) {
                earliestTimestamp = e.timestamp;
            }
        }
        // Учитываем токены, зарезервированные ещё идущими запросами этого пользователя
        currentUsage += reservedTokens.getOrDefault(userId, 0L);

        long userLimit = resolveLimit(userId, roleIds);

        // Безлимит
        if (userLimit < 0) {
            return new QuotaCheckResult(true, currentUsage, -1, 0, 0);
        }

        if (currentUsage >= userLimit) {
            long resetTimestamp = earliestTimestamp != Long.MAX_VALUE ? (earliestTimestamp + windowMs) : (now + windowMs);
            long msUntilReset = Math.max(0, resetTimestamp - now);
            return new QuotaCheckResult(false, currentUsage, userLimit, msUntilReset, resetTimestamp);
        }

        return new QuotaCheckResult(true, currentUsage, userLimit, 0, 0);
    }

    /**
     * Фиксирует расход токенов пользователем после успешного выполнения запроса.
     */
    public synchronized void recordUsage(String userId, long tokens) {
        if (!config.isQuotasEnabled() || tokens <= 0 || userId == null || userId.isBlank()) {
            return;
        }

        long now = System.currentTimeMillis();
        long windowMs = config.getQuotaWindowHours() * 3600_000L;
        long cutoff = now - windowMs;

        List<UsageEntry> entries = userUsage.computeIfAbsent(userId, k -> new ArrayList<>());
        entries.removeIf(e -> e.timestamp < cutoff);
        entries.add(new UsageEntry(now, tokens));

        saveToDisk();
    }

    /**
     * Резервирует ожидаемое потребление токенов на время выполнения запроса,
     * чтобы параллельные запросы одного пользователя не обходили лимит.
     */
    public synchronized void reserve(String userId, long tokens) {
        if (!config.isQuotasEnabled() || tokens <= 0 || userId == null || userId.isBlank()) return;
        reservedTokens.merge(userId, tokens, Long::sum);
    }

    /**
     * Снимает резервацию (вызывать в finally после завершения запроса).
     */
    public synchronized void releaseReservation(String userId, long tokens) {
        if (userId == null || userId.isBlank() || tokens <= 0) return;
        reservedTokens.computeIfPresent(userId, (k, v) -> {
            long next = v - tokens;
            return next > 0 ? next : null;
        });
    }

    /**
     * Вычисляет персональный лимит пользователя с учётом исключений и ролей.
     */
    public long resolveLimit(String userId, List<String> roleIds) {
        // 1. Персональный оверрайд по ID пользователя
        Map<String, Long> customUsers = config.getQuotaCustomUsers();
        if (userId != null && customUsers.containsKey(userId)) {
            return customUsers.get(userId);
        }

        // 2. Лимит по ролям пользователя (выбирается максимальный из назначенных)
        Map<String, Long> customRoles = config.getQuotaCustomRoles();
        if (roleIds != null && !roleIds.isEmpty() && !customRoles.isEmpty()) {
            long maxRoleLimit = Long.MIN_VALUE;
            boolean foundRole = false;
            for (String roleId : roleIds) {
                if (customRoles.containsKey(roleId)) {
                    long rLimit = customRoles.get(roleId);
                    if (rLimit < 0) return -1; // Безлимитная роль
                    if (rLimit > maxRoleLimit) {
                        maxRoleLimit = rLimit;
                        foundRole = true;
                    }
                }
            }
            if (foundRole) {
                return maxRoleLimit;
            }
        }

        // 3. Дефолтный лимит
        return config.getQuotaDefaultLimit();
    }

    /**
     * Форматирует строку для футера Discord-эмбеда:
     * Например: "Квота: 0.42M / 2.0M" или "Квота: 15.4k / 500k" или "Квота: 0.12M / ∞".
     */
    public synchronized String formatQuotaFooter(String userId, List<String> roleIds) {
        if (!config.isQuotasEnabled()) {
            return null;
        }

        QuotaCheckResult status = checkQuota(userId, roleIds);
        String usedStr = formatTokens(status.currentUsage());
        String limitStr = status.isUnlimited() ? "∞" : formatTokens(status.limit());
        return usedStr + " / " + limitStr;
    }

    /**
     * Форматирует количество токенов в компактную строку (например, 1.45M, 850k).
     */
    public static String formatTokens(long tokens) {
        if (tokens >= 1_000_000) {
            return String.format("%.2fM", tokens / 1_000_000.0);
        } else if (tokens >= 1_000) {
            return String.format("%.1fk", tokens / 1_000.0);
        }
        return String.valueOf(tokens);
    }

    /**
     * Форматирует миллисекунды в читаемую строку (например: "1 ч. 24 мин." или "15 мин.").
     */
    public static String formatDuration(long ms) {
        long totalMinutes = Math.max(1, ms / 60_000L);
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;

        if (hours > 0) {
            return hours + " ч. " + (minutes > 0 ? minutes + " мин." : "");
        }
        return minutes + " мин.";
    }

    /**
     * Форматирует таймштамп в точное локальное время сброса (HH:mm).
     */
    public static String formatResetClock(long timestamp) {
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm");
        return sdf.format(new Date(timestamp));
    }

    private void loadFromDisk() {
        if (!storageFile.exists()) return;
        try {
            String json = Files.readString(storageFile.toPath(), StandardCharsets.UTF_8);
            if (json.isBlank()) return;

            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            if (root.has("users") && root.get("users").isJsonObject()) {
                JsonObject usersObj = root.getAsJsonObject("users");
                long now = System.currentTimeMillis();
                long windowMs = config.getQuotaWindowHours() * 3600_000L;
                long cutoff = now - windowMs;

                for (Map.Entry<String, JsonElement> entry : usersObj.entrySet()) {
                    String uid = entry.getKey();
                    if (entry.getValue().isJsonArray()) {
                        JsonArray arr = entry.getValue().getAsJsonArray();
                        List<UsageEntry> list = new ArrayList<>();
                        for (JsonElement item : arr) {
                            if (item.isJsonObject()) {
                                JsonObject obj = item.getAsJsonObject();
                                long ts = obj.has("timestamp") ? obj.get("timestamp").getAsLong() : 0;
                                long tok = obj.has("tokens") ? obj.get("tokens").getAsLong() : 0;
                                if (ts >= cutoff && tok > 0) {
                                    list.add(new UsageEntry(ts, tok));
                                }
                            }
                        }
                        if (!list.isEmpty()) {
                            userUsage.put(uid, list);
                        }
                    }
                }
            }
            logger.info("[TokenQuotaManager] Загружены квоты для " + userUsage.size() + " пользователей из " + storageFile.getName());
        } catch (Exception e) {
            logger.warning("[TokenQuotaManager] Не удалось загрузить quotas.json: " + e.getMessage());
        }
    }

    public synchronized void saveToDisk() {
        try {
            if (storageFile.getParentFile() != null) {
                storageFile.getParentFile().mkdirs();
            }

            JsonObject root = new JsonObject();
            JsonObject usersObj = new JsonObject();

            long now = System.currentTimeMillis();
            long windowMs = config.getQuotaWindowHours() * 3600_000L;
            long cutoff = now - windowMs;

            for (Map.Entry<String, List<UsageEntry>> entry : userUsage.entrySet()) {
                List<UsageEntry> list = entry.getValue();
                list.removeIf(e -> e.timestamp < cutoff);
                if (!list.isEmpty()) {
                    JsonArray arr = new JsonArray();
                    for (UsageEntry ue : list) {
                        JsonObject obj = new JsonObject();
                        obj.addProperty("timestamp", ue.timestamp);
                        obj.addProperty("tokens", ue.tokens);
                        arr.add(obj);
                    }
                    usersObj.add(entry.getKey(), arr);
                }
            }

            root.add("users", usersObj);
            java.nio.file.Path target = storageFile.toPath();
            java.nio.file.Path parent = target.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            java.nio.file.Path tmp = Files.createTempFile(parent, ".quotas-", ".tmp");
            try {
                Files.writeString(tmp, gson.toJson(root), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (Exception e) {
            logger.warning("[TokenQuotaManager] Ошибка сохранения quotas.json: " + e.getMessage());
        }
    }
}
