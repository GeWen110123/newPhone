package com.phone.adb;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SearchGuardTest {
    private static final String STATE_FILE =
            java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "search-guard-test.properties").toString();

    @BeforeEach
    void setUp() {
        // 状态会落盘，测试必须指到临时文件，避免覆盖线上 target/search-guard-state.properties。
        System.setProperty("phone.search-guard.state-file", STATE_FILE);
        SearchGuard.reset();
        SearchGuard.configure(40, 0, 2, 80, 60_000);
    }

    @AfterEach
    void tearDown() {
        SearchGuard.reset();
        SearchGuard.configure(25_000, 20_000, 15, 80, 900_000);
    }

    @Test void consecutiveSearchesAreSpaced() {
        long start = System.currentTimeMillis();
        SearchGuard.beforeSearch("第一次");
        SearchGuard.recordSearch("第一次");
        SearchGuard.beforeSearch("第二次");
        SearchGuard.recordSearch("第二次");
        assertTrue(System.currentTimeMillis() - start >= 40, "两次搜索之间必须等待最小间隔");
        assertFalse(SearchGuard.isCoolingDown());
    }

    @Test void hourlyQuotaEntersCooldown() {
        SearchGuard.beforeSearch("第1次");
        SearchGuard.recordSearch("第1次");
        SearchGuard.beforeSearch("第2次");
        SearchGuard.recordSearch("第2次");

        SearchThrottledException error = assertThrows(SearchThrottledException.class,
                () -> SearchGuard.beforeSearch("第3次"));
        assertTrue(error.getRetryAfterMs() > 0);
        assertTrue(SearchGuard.isCoolingDown());
        // 冷却期内再调用必须快速失败，不能真的去点搜索。
        assertThrows(SearchThrottledException.class, () -> SearchGuard.beforeSearch("第4次"));
    }

    @Test void dailyQuotaLocksUntilNextReset() {
        // 每小时上限放宽到 100，确保先撞到的是"每日配额"而不是"每小时配额"。
        SearchGuard.configure(10, 0, 100, 2, 60_000);
        SearchGuard.beforeSearch("第1次");
        SearchGuard.recordSearch("第1次");
        SearchGuard.beforeSearch("第2次");
        SearchGuard.recordSearch("第2次");
        assertEquals(2, SearchGuard.todaySearchCount());

        SearchThrottledException error = assertThrows(SearchThrottledException.class,
                () -> SearchGuard.beforeSearch("第3次"));
        assertTrue(SearchGuard.isDailyExhausted(), "超出每日配额后必须标记配额耗尽");
        // 配额按自然日重置，冷却至少要跨到明天，不能是 60 秒这种短冷却。
        assertTrue(error.getRetryAfterMs() > 60 * 60_000L,
                "日配额冷却必须锁到次日，实际 " + error.getRetryAfterMs() + "ms");
        assertTrue(SearchGuard.cooldownReason().contains("上限"));
    }

    @Test void dailyExhaustedBlocksEvenWhenCalledRepeatedly() {
        SearchGuard.configure(10, 0, 100, 1, 60_000);
        SearchGuard.beforeSearch("唯一一次");
        SearchGuard.recordSearch("唯一一次");
        assertThrows(SearchThrottledException.class, () -> SearchGuard.beforeSearch("超限"));
        // 冷却期内反复调用只能快速失败，不得真的去点搜索。
        assertThrows(SearchThrottledException.class, () -> SearchGuard.beforeSearch("再来一次"));
        assertTrue(SearchGuard.isDailyExhausted());
    }

    @Test void continuousSearchFailuresEscalateToNextDayLock() {
        // 单次 -20013 只按临时风控冷却；同一天连续出现则判定当日配额耗尽，锁到次日。
        SearchThrottledException first = assertThrows(SearchThrottledException.class,
                () -> SearchGuard.blockOnSearchFailure("搜索结果页", "网络错误(-20013)", "已暂停搜索"));
        assertEquals(60_000L, first.getRetryAfterMs(), "单次失败应只做短暂冷却");
        assertFalse(SearchGuard.isDailyExhausted(), "单次失败不能判定配额耗尽");

        SearchThrottledException second = assertThrows(SearchThrottledException.class,
                () -> SearchGuard.blockOnSearchFailure("搜索结果页", "网络错误(-20013)", "已暂停搜索"));
        assertTrue(second.getRetryAfterMs() > 60 * 60_000L, "连续失败必须锁到次日");
        assertTrue(SearchGuard.isDailyExhausted());
    }

    @Test void successfulSearchClearsFailureStreak() {
        assertThrows(SearchThrottledException.class,
                () -> SearchGuard.blockOnSearchFailure("搜索结果页", "网络错误(-20013)", "已暂停搜索"));
        SearchGuard.markSearchSucceeded();
        // 计数已清零，再失败一次仍只做临时冷却。
        SearchThrottledException again = assertThrows(SearchThrottledException.class,
                () -> SearchGuard.blockOnSearchFailure("搜索结果页", "网络错误(-20013)", "已暂停搜索"));
        assertEquals(60_000L, again.getRetryAfterMs());
    }

    @Test void stateIsPersistedSoRestartKeepsQuotaLock() throws Exception {
        SearchGuard.configure(10, 0, 100, 1, 60_000);
        SearchGuard.beforeSearch("唯一一次");
        SearchGuard.recordSearch("唯一一次");
        assertThrows(SearchThrottledException.class, () -> SearchGuard.beforeSearch("超限"));

        // 落盘后重启（新进程）应能直接读到"今日配额已耗尽"，不必再撞两次接口。
        java.util.Properties props = new java.util.Properties();
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(java.nio.file.Paths.get(STATE_FILE))) {
            props.load(in);
        }
        assertEquals("true", props.getProperty("dailyExhausted"));
        assertEquals("true", props.getProperty("quotaLocked"));
        assertTrue(Long.parseLong(props.getProperty("blockedUntil")) > System.currentTimeMillis());
        assertEquals(java.time.LocalDate.now().toString(), props.getProperty("dailyKey"));
    }

    @Test void emulatorSerialsCoverLdplayerAndTcpDevices() {        assertTrue(EmulatorRuntime.isEmulatorSerial("emulator-5554"));
        assertTrue(EmulatorRuntime.isEmulatorSerial("emulator-5668"));
        assertTrue(EmulatorRuntime.isEmulatorSerial("127.0.0.1:5555"));
        assertTrue(EmulatorRuntime.isEmulatorSerial("localhost:5557"));
        assertFalse(EmulatorRuntime.isEmulatorSerial("physical-device"));
        assertFalse(EmulatorRuntime.isEmulatorSerial(""));
        assertFalse(EmulatorRuntime.isEmulatorSerial(null));
    }
}
