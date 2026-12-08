package com.phone.adb;

import io.appium.java_client.MobileElement;
import org.openqa.selenium.By;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

/**
 * 抖音搜索节流器。
 *
 * <p>抖音对"短时间内反复搜索"有风控：先出现"操作频繁/请稍后再试"，继续点击会升级为
 * 滑块验证甚至限制搜索。所有自动化搜索入口（账号、地址、综合视频）都必须先经过这里：</p>
 *
 * <ul>
 *   <li>两次搜索之间至少间隔 {@code min-interval}，并叠加随机抖动，模拟人工节奏；</li>
 *   <li>一小时内最多 {@code max-per-hour} 次搜索，一天最多 {@code daily-limit} 次；</li>
 *   <li>页面出现风控提示时立刻进入长冷却，期间所有任务快速失败等待重试，不再点搜索。</li>
 * </ul>
 *
 * <p>节流是进程级的：同一台机器上多个任务共用同一个节奏，避免并发把搜索频率放大。</p>
 *
 * <p><b>2026-12-02 修正</b>：实测发现抖音除了"操作频繁"，还有两类硬限制，必须区别对待：</p>
 * <ul>
 *   <li>{@code -20013 网络错误}：设备网络正常（首页照样能播视频）但搜索结果接口报错，
 *       本质是搜索维度被限流，属于<b>当日配额接近耗尽</b>的早期信号；</li>
 *   <li>{@code -40001 您今日的搜索次数已达上限}：<b>当日配额已经耗尽</b>，配额按天重置，
 *       等 15 分钟再试只会白白多打一次接口，必须直接锁到次日凌晨。</li>
 * </ul>
 */
public final class SearchGuard {
    private static final Logger logger = Logger.getLogger(SearchGuard.class.getName());

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;

    /** 两次搜索的最小间隔与随机抖动上限，默认 25s + 0~20s。 */
    private static volatile long minIntervalMs = 25_000L;
    private static volatile long jitterMs = 20_000L;
    /** 一小时内允许的搜索次数。 */
    private static volatile int maxPerHour = 15;
    /** 一天内允许的搜索次数。实测 278 次/天必然触发"今日搜索次数已达上限"，故大幅收紧。 */
    private static volatile int maxPerDay = 80;
    /** 命中临时风控后的冷却时长，默认 15 分钟。 */
    private static volatile long blockCooldownMs = 15 * MINUTE;

    /** 最近一小时内的搜索时间戳，用于小时配额。 */
    private static final Deque<Long> recentSearches = new ArrayDeque<>();
    private static long lastSearchAt = 0L;
    private static long blockedUntil = 0L;
    private static String blockedReason = "";
    /** 当日是否已被抖音判定"搜索次数已达上限"；true 时不再试图搜索，直到次日配额重置。 */
    private static boolean dailyExhausted = false;
    /** 当日搜索计数所属的自然日（yyyy-MM-dd）与计数。 */
    private static String dailyKey = "";
    private static int dailyCount = 0;
    /** 当日"连续搜索失败"计数：成功进入主页即清零，用于区分偶发抖动与配额耗尽。 */
    private static int searchFailureStreak = 0;
    /** 连续失败达到该次数就升级为"锁到次日"，默认 2 次（1 次留给真实网络抖动）。 */
    private static final int FAILURE_PATIENCE = 2;

    /** 当前冷却是否属于"配额耗尽"型（跨日才失效）。必须持久化，不能靠文案猜。 */
    private static boolean quotaLocked = false;
    /** 状态是否已从磁盘加载过。 */
    private static boolean stateLoaded = false;

    private SearchGuard() {
    }

    /** 状态文件路径：进程重启后仍能记住"今日配额已耗尽"，避免每次重启都白撞两次接口。 */
    private static String statePath() {
        String path = System.getProperty("phone.search-guard.state-file");
        if (path == null || path.isBlank()) path = System.getenv("DOUYIN_SEARCH_STATE_FILE");
        return path == null || path.isBlank() ? "target/search-guard-state.properties" : path;
    }

    /** 首次访问时从磁盘恢复状态；跨自然日按新的一天处理。 */
    private static void ensureStateLoaded() {
        if (stateLoaded) return;
        stateLoaded = true;
        java.nio.file.Path path = java.nio.file.Paths.get(statePath());
        if (!java.nio.file.Files.isReadable(path)) return;
        java.util.Properties props = new java.util.Properties();
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(path)) {
            props.load(in);
        } catch (java.io.IOException | RuntimeException e) {
            logger.warning("读取搜索节流状态失败，按全新状态处理: " + e.getMessage());
            return;
        }
        dailyKey = props.getProperty("dailyKey", "");
        dailyCount = parseInt(props.getProperty("dailyCount"), 0);
        dailyExhausted = Boolean.parseBoolean(props.getProperty("dailyExhausted", "false"));
        quotaLocked = Boolean.parseBoolean(props.getProperty("quotaLocked", "false"));
        blockedUntil = parseLong(props.getProperty("blockedUntil"), 0L);
        blockedReason = props.getProperty("blockedReason", "");
        searchFailureStreak = parseInt(props.getProperty("searchFailureStreak"), 0);
        rollDailyIfNeeded(System.currentTimeMillis());
        if (blockedUntil > System.currentTimeMillis()) {
            logger.info("已恢复搜索节流状态: 今日已搜索 " + dailyCount + "/" + maxPerDay
                    + " 次，冷却剩余约 " + ((blockedUntil - System.currentTimeMillis()) / 60_000L)
                    + " 分钟（" + blockedReason + "）");
        }
    }

    /** 落盘当前节流状态。失败不影响采集，只丢"重启后仍记得"的能力。 */
    private static void persist() {
        java.util.Properties props = new java.util.Properties();
        props.setProperty("dailyKey", dailyKey);
        props.setProperty("dailyCount", String.valueOf(dailyCount));
        props.setProperty("dailyExhausted", String.valueOf(dailyExhausted));
        props.setProperty("quotaLocked", String.valueOf(quotaLocked));
        props.setProperty("blockedUntil", String.valueOf(blockedUntil));
        props.setProperty("blockedReason", blockedReason == null ? "" : blockedReason);
        props.setProperty("searchFailureStreak", String.valueOf(searchFailureStreak));
        java.nio.file.Path path = java.nio.file.Paths.get(statePath());
        try {
            if (path.getParent() != null) java.nio.file.Files.createDirectories(path.getParent());
            try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(path)) {
                props.store(out, "SearchGuard state");
            }
        } catch (java.io.IOException | RuntimeException e) {
            logger.warning("保存搜索节流状态失败: " + e.getMessage());
        }
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return raw == null ? fallback : Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return raw == null ? fallback : Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static synchronized void configure(long minInterval, long jitter, int perHour, long cooldown) {
        configure(minInterval, jitter, perHour, maxPerDay, cooldown);
    }

    public static synchronized void configure(long minInterval, long jitter, int perHour, int perDay, long cooldown) {
        if (minInterval > 0) minIntervalMs = minInterval;
        if (jitter >= 0) jitterMs = jitter;
        if (perHour > 0) maxPerHour = perHour;
        if (perDay > 0) maxPerDay = perDay;
        if (cooldown > 0) blockCooldownMs = cooldown;
        logger.info("搜索节流配置: 间隔 " + minIntervalMs / 1000 + "s + 抖动 " + jitterMs / 1000
                + "s，每小时上限 " + maxPerHour + " 次，每日上限 " + maxPerDay + " 次，风控冷却 "
                + blockCooldownMs / 1000 + "s");
        ensureStateLoaded();
    }

    /** 当日搜索配额是否已被抖音判定耗尽（true 时调度器应停止下发需要搜索的任务）。 */
    public static synchronized boolean isDailyExhausted() {
        ensureStateLoaded();
        rollDailyIfNeeded(System.currentTimeMillis());
        return dailyExhausted;
    }

    /** 当日已登记的搜索次数，用于日志与人工评估配额水位。 */
    public static synchronized int todaySearchCount() {
        ensureStateLoaded();
        rollDailyIfNeeded(System.currentTimeMillis());
        return dailyCount;
    }

    /** 是否处于风控冷却期（调度器据此暂不下发任务）。 */
    public static synchronized boolean isCoolingDown() {
        ensureStateLoaded();
        rollDailyIfNeeded(System.currentTimeMillis());
        return System.currentTimeMillis() < blockedUntil;
    }

    public static synchronized long cooldownRemainingMs() {
        ensureStateLoaded();
        return Math.max(0L, blockedUntil - System.currentTimeMillis());
    }

    public static synchronized String cooldownReason() {
        ensureStateLoaded();
        return blockedReason;
    }

    /**
     * 搜索前置检查：必要时等待，超配额或冷却中直接抛出 {@link SearchThrottledException}。
     *
     * @param scene 搜索场景描述，仅用于日志与异常信息
     */
    public static void beforeSearch(String scene) {
        long waitMs;
        long now = System.currentTimeMillis();
        synchronized (SearchGuard.class) {
            ensureStateLoaded();
            if (now < blockedUntil) {
                throw new SearchThrottledException(
                        "搜索风控冷却中" + (blockedReason.isEmpty() ? "" : "（" + blockedReason + "）"),
                        blockedUntil - now);
            }
            rollDailyIfNeeded(now);
            if (dailyExhausted) {
                // 抖音已明确"今日搜索次数已达上限"，配额按自然日重置，等到次日再试。
                quotaLocked = true;
                lockUntilNextReset("抖音提示今日搜索次数已达上限");
                persist();
                throw new SearchThrottledException(blockedReason, blockedUntil - now);
            }
            if (dailyCount >= maxPerDay) {
                dailyExhausted = true;
                quotaLocked = true;
                lockUntilNextReset("今日搜索已达自设上限 " + maxPerDay + " 次");
                persist();
                throw new SearchThrottledException(blockedReason, blockedUntil - now);
            }
            prune(now);
            if (recentSearches.size() >= maxPerHour) {
                blockedUntil = now + blockCooldownMs;
                blockedReason = "近一小时搜索已达 " + maxPerHour + " 次";
                persist();
                throw new SearchThrottledException(blockedReason, blockCooldownMs);
            }
            long target = lastSearchAt + minIntervalMs
                    + ThreadLocalRandom.current().nextLong(Math.max(1L, jitterMs));
            waitMs = target - now;
        }
        if (waitMs > 0) {
            logger.info("搜索节流：等待 " + (waitMs / 1000) + " 秒后再搜索 " + scene);
            sleepOrCancel(waitMs, "搜索节流等待被取消: " + scene);
        }
    }

    /** 搜索已提交，登记本次搜索时间，参与间隔、小时配额与每日配额计算。 */
    public static synchronized void recordSearch(String scene) {
        ensureStateLoaded();
        long now = System.currentTimeMillis();
        rollDailyIfNeeded(now);
        lastSearchAt = now;
        dailyCount++;
        recentSearches.addLast(now);
        prune(now);
        persist();
        logger.info("已登记搜索 " + scene + "（近一小时第 " + recentSearches.size() + " 次，今日第 "
                + dailyCount + "/" + maxPerDay + " 次）");
    }

    /**
     * 搜索结果页风控检测。命中"操作频繁/请稍后再试/安全验证"时进入长冷却并抛出异常，
     * 避免继续翻页或再次搜索把限制升级为账号级封控。
     */
    public static void detectBlocked(io.appium.java_client.AppiumDriver<MobileElement> driver, String scene) {
        if (driver == null) return;
        // 字节安全验证（拼图滑块）是独立 Activity，弹窗正文在 WebView 里，无障碍树抓不到文案，
        // 只能按 Activity 判定；漏判会让搜索在"已被拦"的状态下反复重试，直接把风控升高一档。
        if (onVerifyActivity(driver)) {
            block(scene, "页面停留在字节安全验证（滑块拼图）", "抖音要求完成安全验证，已暂停搜索");
        }
        try {
            List<MobileElement> hits = driver.findElements(By.xpath(RISK_XPATH));
            if (hits.stream().noneMatch(MobileElement::isDisplayed)) return;
        } catch (Exception e) {
            // 风控检测失败不能阻断采集，按未命中处理。
            return;
        }
        block(scene, "页面提示搜索过于频繁", "抖音提示搜索过于频繁，已暂停搜索");
    }

    /** 命中风控：登记冷却并抛出。 */
    static void block(String scene, String reason, String message) {
        synchronized (SearchGuard.class) {
            blockedUntil = System.currentTimeMillis() + blockCooldownMs;
            blockedReason = reason;
            quotaLocked = false;
            persist();
        }
        logger.warning("检测到抖音搜索风控（" + reason + "），进入 " + (blockCooldownMs / 1000)
                + " 秒冷却: " + scene);
        throw new SearchThrottledException(message, blockCooldownMs);
    }

    /**
     * 搜索结果页异常（{@code -20013 网络错误}）统一入口：先按临时限流冷却，连续失败则升级为锁到次日。
     *
     * <p>实测抖音在"当日配额耗尽"时会交替返回两种提示：{@code -20013 网络错误} 与
     * {@code -40001 您今日的搜索次数已达上限}，它们其实是同一件事。所以单次 {@code -20013}
     * 只冷却 15 分钟（可能是真抖动），但当日连续出现就判定为配额耗尽，不再无意义地反复重试。</p>
     */
    static void blockOnSearchFailure(String scene, String reason, String message) {
        int streak;
        synchronized (SearchGuard.class) {
            ensureStateLoaded();
            rollDailyIfNeeded(System.currentTimeMillis());
            streak = ++searchFailureStreak;
            persist();
        }
        if (streak >= FAILURE_PATIENCE) {
            blockUntilNextDay(scene, reason + "（当日连续第 " + streak + " 次搜索失败，判定配额已耗尽）", message);
        }
        block(scene, reason, message);
    }

    /** 成功进入目标主页：清零"连续搜索失败"计数。 */
    public static synchronized void markSearchSucceeded() {
        ensureStateLoaded();
        if (searchFailureStreak > 0) {
            logger.info("搜索已成功，连续失败计数由 " + searchFailureStreak + " 清零");
        }
        searchFailureStreak = 0;
        persist();
    }

    /**
     * 抖音明确提示"今日搜索次数已达上限"：当日配额彻底耗尽，锁到次日配额重置。
     *
     * <p>这种情况等十几分钟毫无意义——配额是按自然日算的。原来把它当临时风控处理，
     * 结果调度器每 15 分钟就去撞一次，一天白白多打几十次接口。</p>
     */
    static void blockUntilNextDay(String scene, String reason, String message) {
        long remainMs;
        synchronized (SearchGuard.class) {
            ensureStateLoaded();
            dailyExhausted = true;
            quotaLocked = true;
            lockUntilNextReset(reason);
            persist();
            remainMs = blockedUntil - System.currentTimeMillis();
        }
        logger.warning("抖音提示搜索次数已达上限（" + reason + "），今日不再搜索，"
                + "约 " + (remainMs / 60_000L) + " 分钟后（次日）恢复: " + scene);
        throw new SearchThrottledException(message, remainMs);
    }

    /**
     * 把冷却终点推到次日配额重置时刻（次日 00:00 + 0~10 分钟抖动）。
     * 抖音的日配额按自然日计算，重置时刻不精确，加抖动避免所有实例同时开闸。
     */
    private static void lockUntilNextReset(String reason) {
        java.time.LocalDateTime nextDay = java.time.LocalDate.now().plusDays(1).atStartOfDay()
                .plusMinutes(ThreadLocalRandom.current().nextLong(11));
        long until = nextDay.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        // 若已有更晚的冷却终点，保留更晚的那个。
        if (until > blockedUntil) blockedUntil = until;
        blockedReason = reason;
    }

    /** 跨自然日时把当日计数清零，并解除"配额耗尽"状态。 */
    private static void rollDailyIfNeeded(long now) {
        String today = java.time.LocalDate.now().toString();
        if (!today.equals(dailyKey)) {
            if (!dailyKey.isEmpty()) {
                logger.info("跨自然日，搜索日配额重置（昨日 " + dailyKey + " 共搜索 " + dailyCount + " 次）");
            }
            dailyKey = today;
            dailyCount = 0;
            dailyExhausted = false;
            searchFailureStreak = 0;
            if (quotaLocked) {
                // 只有"配额类"冷却会因跨日而失效，临时风控冷却保持原样。
                blockedUntil = 0L;
                blockedReason = "";
                quotaLocked = false;
            }
        }
    }

    /** 字节安全验证页（BdTuringVerifyActivity / bytedance bdturing）会顶掉搜索流程。 */
    private static boolean onVerifyActivity(io.appium.java_client.AppiumDriver<MobileElement> driver) {
        try {
            if (!(driver instanceof io.appium.java_client.android.AndroidDriver)) return false;
            String activity = ((io.appium.java_client.android.AndroidDriver<?>) driver).currentActivity();
            return activity != null && activity.toLowerCase(java.util.Locale.ROOT).contains("bdturing");
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 提交搜索后的随机停顿，缓解"秒搜秒滑"的机械特征。 */
    public static void settle(long baseMs, long spreadMs) {
        long wait = baseMs + ThreadLocalRandom.current().nextLong(Math.max(1L, spreadMs));
        sleepOrCancel(wait, "搜索后等待被取消");
    }

    /** 仅用于测试或人工重置。重置后不再回读磁盘旧状态，也不覆盖磁盘文件。 */
    public static synchronized void reset() {
        recentSearches.clear();
        lastSearchAt = 0L;
        blockedUntil = 0L;
        blockedReason = "";
        dailyExhausted = false;
        quotaLocked = false;
        dailyKey = "";
        dailyCount = 0;
        searchFailureStreak = 0;
        stateLoaded = true;
    }

    private static void prune(long now) {
        while (!recentSearches.isEmpty() && recentSearches.peekFirst() <= now - HOUR) {
            recentSearches.pollFirst();
        }
    }

    private static void sleepOrCancel(long millis, String message) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(message, e);
        }
    }

    /** 风控提示/验证页的稳定文本；只匹配抖音包，避免系统或其他应用文案误判。 */
    static final String RISK_XPATH = "//*[@package='com.ss.android.ugc.aweme' and ("
            + "contains(@text,'操作频繁') or contains(@content-desc,'操作频繁')"
            + " or contains(@text,'访问频繁') or contains(@content-desc,'访问频繁')"
            + " or contains(@text,'请求过于频繁') or contains(@text,'系统繁忙')"
            + " or contains(@text,'请稍后再试') or contains(@text,'稍后再试')"
            + " or contains(@text,'安全验证') or contains(@text,'拖动滑块')"
            + " or contains(@content-desc,'安全验证') or contains(@content-desc,'拖动滑块')"
            // 字节拼图滑块（turing SDK）的标题与操作提示；部分版本会以原生 TextView 暴露
            + " or contains(@text,'请完成下列验证') or contains(@content-desc,'请完成下列验证')"
            + " or contains(@text,'完成上方拼图') or contains(@content-desc,'完成上方拼图')"
            + " or contains(@text,'按住左边按钮拖动'))]";
}
