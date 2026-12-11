package com.phone.adb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

/** Opt in to checking the configured emulator; does not submit jobs or write to the database. */
@EnabledIfEnvironmentVariable(named = "DOUYIN_LIVE_TEST_SERIAL", matches = "emulator-[0-9]+")
class LiveDouyinDeviceTest {
    @Test void readsDouyinUiFromEmulator() throws Exception {
        String serial = System.getenv("DOUYIN_LIVE_TEST_SERIAL");
        var driver = AndroidCollector.current().connect(serial);
        try {
            assertEquals("com.ss.android.ugc.aweme", driver.getCurrentPackage());
            assertTrue(driver.getPageSource().contains("com.ss.android.ugc.aweme"), "抖音未返回可读的 UI 节点");
            System.out.printf("[emulator] device=%s session=%s package=%s activity=%s pageSource=readable%n",
                    serial, driver.getSessionId(), driver.getCurrentPackage(), driver.currentActivity());
        } finally {
            driver.quit();
        }
    }
}
