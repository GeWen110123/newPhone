package com.phone.adb;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 按设备隔离目标应用；未登记的旧设备始终沿用抖音。 */
public final class DeviceProfiles {
    public static final String DOUYIN = "com.ss.android.ugc.aweme";
    public static final String TIKTOK = "com.zhiliaoapp.musically";
    public static final String TIKTOK_ASIA = "com.ss.android.ugc.trill";
    public static final String DEFAULT_TIKTOK_SERIAL = "192.168.0.27:5555";
    private static final Map<String, String> PACKAGES = new ConcurrentHashMap<>();

    private DeviceProfiles() {}

    public static String tiktokSerial() {
        return AndroidCollector.setting("TIKTOK_SERIAL", DEFAULT_TIKTOK_SERIAL);
    }

    public static String appPackage(String serial) {
        String device = serial == null ? "" : serial.trim();
        String registered = PACKAGES.get(device);
        // 专用 TikTok 端点不能被设备表里遗留的抖音包名覆盖。
        if (device.equals(tiktokSerial())) {
            return AndroidCollector.setting("TIKTOK_APP_PACKAGE", isTikTokPackage(registered) ? registered : TIKTOK);
        }
        return registered == null ? DOUYIN : registered;
    }

    public static boolean isTikTok(String serial) {
        return isTikTokPackage(appPackage(serial));
    }

    public static boolean isTikTokPackage(String appPackage) {
        return TIKTOK.equals(appPackage) || TIKTOK_ASIA.equals(appPackage);
    }

    public static void register(String serial, String appPackage) {
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("设备码不能为空");
        if (!DOUYIN.equals(appPackage) && !isTikTokPackage(appPackage)) {
            throw new IllegalArgumentException("不支持的采集应用: " + appPackage);
        }
        PACKAGES.put(serial.trim(), appPackage);
    }

    public static String displayName(String appPackage) {
        return isTikTokPackage(appPackage) ? "TikTok" : "抖音";
    }
}
