package com.phone.adb;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设备熔断器行为：连续失败达阈值后暂停下发，成功后解除。
 */
class DeviceHealthGuardTest {

    @AfterEach
    void reset() {
        DeviceHealthGuard.configure(3, 900);
        DeviceHealthGuard.recordSuccess("emulator-5554");
    }

    @Test
    void pausesAfterConsecutiveFailures() {
        DeviceHealthGuard.configure(3, 900);
        DeviceHealthGuard.recordFailure("emulator-5554", "抖音崩溃");
        DeviceHealthGuard.recordFailure("emulator-5554", "抖音崩溃");
        assertFalse(DeviceHealthGuard.isPaused(), "两次失败不应触发熔断");

        DeviceHealthGuard.recordFailure("emulator-5554", "抖音崩溃");
        assertTrue(DeviceHealthGuard.isPaused(), "三次失败应触发熔断");
        assertTrue(DeviceHealthGuard.pauseRemainingMs() > 0);
        assertTrue(DeviceHealthGuard.pauseReason().contains("emulator-5554"));
    }

    @Test
    void successClearsStreakAndPause() {
        DeviceHealthGuard.configure(2, 900);
        DeviceHealthGuard.recordFailure("emulator-5554", "抖音崩溃");
        DeviceHealthGuard.recordFailure("emulator-5554", "抖音崩溃");
        assertTrue(DeviceHealthGuard.isPaused());

        DeviceHealthGuard.recordSuccess("emulator-5554");
        assertFalse(DeviceHealthGuard.isPaused(), "采集成功应解除熔断");

        // 解除后计数清零，单次失败不应立刻再次熔断。
        DeviceHealthGuard.recordFailure("emulator-5554", "抖音崩溃");
        assertFalse(DeviceHealthGuard.isPaused());
    }

    @Test
    void ignoresBlankDevice() {
        DeviceHealthGuard.configure(1, 900);
        DeviceHealthGuard.recordFailure("", "抖音崩溃");
        DeviceHealthGuard.recordFailure(null, "抖音崩溃");
        assertFalse(DeviceHealthGuard.isPaused(), "没有设备号时不应熔断");
    }
}
