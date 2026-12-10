package com.phone.adb;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 设备 → 目标应用包名 的注册表。
 *
 * <p>此前采集链路只有一个全局包名（{@code DOUYIN_APP_PACKAGE}），因为只有一台雷电实例。
 * 接入蓝叠后同一后端要同时服务两类设备：雷电里是抖音（{@code com.ss.android.ugc.aweme}），
 * 蓝叠里是 TikTok（{@code com.ss.android.ugc.trill}）。Appium 的 appPackage / appActivity、
 * 冷启动、安装校验都必须按「当前设备」取包名，否则会把 A 设备的包名下发给 B 设备。</p>
 *
 * <p>注册表由设备登记（{@code /module/device/register}）写入，也可以在启动时从
 * {@code DOUYIN_DEVICE_PACKAGES}（格式 {@code 序列号:包名,序列号:包名}）预置。
 * 没有登记的设备回落到全局默认包名，保持单设备场景（雷电 + 抖音）行为完全不变。</p>
 */
public final class DeviceProfiles {
    /** 抖音（国内版）。 */
    public static final String DOUYIN = "com.ss.android.ugc.aweme";
    /** TikTok（国际版，蓝叠实测包名）。 */
    public static final String TIKTOK = "com.ss.android.ugc.trill";
    /** TikTok 早期/部分渠道包名，仅用于识别「这台设备装的是 TikTok 系」。 */
    public static final String TIKTOK_LEGACY = "com.zhiliaoapp.musically";

    /** 可采集的目标应用，按优先级排列：抖音 → TikTok → TikTok 旧包名。 */
    private static final String[] COLLECTABLE = {DOUYIN, TIKTOK, TIKTOK_LEGACY};

    private static final Map<String, String> PACKAGES = new ConcurrentHashMap<>();

    private DeviceProfiles() {
    }

    static {
        String preset = AndroidCollector.setting("DOUYIN_DEVICE_PACKAGES", "");
        if (!preset.isBlank()) {
            for (String entry : preset.split(",")) {
                int split = entry.indexOf(':');
                if (split <= 0 || split == entry.length() - 1) continue;
                String serial = entry.substring(0, split).trim();
                String appPackage = entry.substring(split + 1).trim();
                if (!serial.isEmpty() && !appPackage.isEmpty()) PACKAGES.put(serial, appPackage);
            }
        }
    }

    /** 该设备应采集的应用包名；未登记时回落到全局默认（抖音）。 */
    public static String appPackage(String deviceId) {
        if (deviceId != null) {
            String registered = PACKAGES.get(deviceId.trim());
            if (registered != null && !registered.isBlank()) return registered;
        }
        return AndroidCollector.setting("DOUYIN_APP_PACKAGE", DOUYIN);
    }

    public static void register(String deviceId, String appPackage) {
        if (deviceId == null || deviceId.isBlank()) return;
        if (appPackage == null || appPackage.isBlank()) PACKAGES.remove(deviceId.trim());
        else PACKAGES.put(deviceId.trim(), appPackage.trim());
    }

    public static void unregister(String deviceId) {
        if (deviceId != null) PACKAGES.remove(deviceId.trim());
    }

    public static Map<String, String> snapshot() {
        return new LinkedHashMap<>(PACKAGES);
    }

    /**
     * 从 {@code pm list packages} 输出里挑出可采集的目标包名。
     *
     * @return 命中的包名；一个都没装时返回 {@code null}
     */
    public static String detectPackage(String pmListOutput) {
        if (pmListOutput == null || pmListOutput.isBlank()) return null;
        for (String candidate : COLLECTABLE) {
            for (String line : pmListOutput.split("\\R")) {
                if (line.trim().equals("package:" + candidate)) return candidate;
            }
        }
        return null;
    }

    /** 包名是否属于可采集的目标应用。 */
    public static boolean isCollectable(String appPackage) {
        if (appPackage == null) return false;
        for (String candidate : COLLECTABLE) {
            if (candidate.equals(appPackage.trim())) return true;
        }
        return false;
    }

    /** 包名对应的应用展示名，用于设备登记日志与前端提示。 */
    public static String displayName(String appPackage) {
        if (TIKTOK.equals(appPackage) || TIKTOK_LEGACY.equals(appPackage)) return "TikTok";
        if (DOUYIN.equals(appPackage)) return "抖音";
        return appPackage == null ? "未知应用" : appPackage;
    }
}
