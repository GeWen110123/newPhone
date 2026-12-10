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
 *
 * <p>TikTok 采集链路（{@code com.phone.adb.TikTok*}）另外依赖三条约定：
 * 专用设备序列号 {@link #tiktokSerial()}、包名判定 {@link #isTikTokPackage(String)}
 * 与 {@link #TIKTOK_ASIA} 别名，保证「同一后端跑抖音 + TikTok」时路由不串。</p>
 */
public final class DeviceProfiles {
    /** 抖音（国内版）。 */
    public static final String DOUYIN = "com.ss.android.ugc.aweme";
    /** TikTok（国际版，蓝叠实测包名）。 */
    public static final String TIKTOK = "com.ss.android.ugc.trill";
    /**
     * TikTok 亚区包名，与 {@link #TIKTOK} 同值。
     *
     * <p>TikTok 采集链路按「TIKTOK / TIKTOK_ASIA 双包名」写法判定设备归属，
     * 这里保留别名，避免两套代码各自维护同名常量。</p>
     */
    public static final String TIKTOK_ASIA = TIKTOK;
    /** TikTok 早期/部分渠道包名，仅用于识别「这台设备装的是 TikTok 系」。 */
    public static final String TIKTOK_LEGACY = "com.zhiliaoapp.musically";

    /** 专用 TikTok 设备（局域网里的那台）默认序列号，可用 {@code TIKTOK_SERIAL} 覆盖。 */
    public static final String DEFAULT_TIKTOK_SERIAL = "192.168.0.27:5555";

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

    /** 专用 TikTok 设备序列号；默认 {@link #DEFAULT_TIKTOK_SERIAL}。 */
    public static String tiktokSerial() {
        return AndroidCollector.setting("TIKTOK_SERIAL", DEFAULT_TIKTOK_SERIAL);
    }

    /**
     * 该设备应采集的应用包名；未登记时回落到全局默认（抖音）。
     *
     * <p>专用 TikTok 端点做一次兜底：设备表里若还留着历史登记的抖音包名，不能覆盖
     * TikTok 采集，否则 TikTok 任务会在建会话阶段用错包名。</p>
     */
    public static String appPackage(String deviceId) {
        String serial = deviceId == null ? "" : deviceId.trim();
        String registered = serial.isEmpty() ? null : PACKAGES.get(serial);
        if (!serial.isEmpty() && serial.equals(tiktokSerial())) {
            String fallback = AndroidCollector.setting("TIKTOK_APP_PACKAGE", TIKTOK);
            String candidate = isTikTokPackage(registered) ? registered : fallback;
            return isTikTokPackage(candidate) ? candidate : TIKTOK;
        }
        if (registered != null && !registered.isBlank()) return registered;
        return AndroidCollector.setting("DOUYIN_APP_PACKAGE", DOUYIN);
    }

    /**
     * 登记（或清除）一台设备的包名。
     *
     * <p>包名为空表示「这台设备探测不到目标应用」，直接移除登记而不是保留旧值，
     * 避免沿用上一次的错误包名；这里不做白名单校验，库里的历史包名也要能原样载入。</p>
     */
    public static void register(String deviceId, String appPackage) {
        if (deviceId == null || deviceId.isBlank()) return;
        String serial = deviceId.trim();
        if (appPackage == null || appPackage.isBlank()) PACKAGES.remove(serial);
        else PACKAGES.put(serial, appPackage.trim());
    }

    public static void unregister(String deviceId) {
        if (deviceId != null) PACKAGES.remove(deviceId.trim());
    }

    public static Map<String, String> snapshot() {
        return new LinkedHashMap<>(PACKAGES);
    }

    /** 该设备是否配置为 TikTok（抖音设备返回 false）。 */
    public static boolean isTikTok(String deviceId) {
        return isTikTokPackage(appPackage(deviceId));
    }

    /** 包名是否属于 TikTok 系（新版 trill / 旧版 musically）。 */
    public static boolean isTikTokPackage(String appPackage) {
        if (appPackage == null) return false;
        String value = appPackage.trim();
        return TIKTOK.equals(value) || TIKTOK_LEGACY.equals(value);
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
