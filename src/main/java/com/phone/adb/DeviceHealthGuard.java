package com.phone.adb;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * 设备健康熔断器。
 *
 * <p>雷电模拟器上的抖音是 arm64 应用，靠 houdini 翻译层跑在 x86 上，播放视频时会在
 * {@code vod_st_man} 线程里 SIGSEGV（{@code libhoudini.so}）。这是环境级故障，
 * 代码无法修复，但可以让它<strong>不要继续消耗任务</strong>：</p>
 *
 * <ul>
 *   <li>连续 {@code crash-threshold} 次「抖音崩溃 / 首页未就绪」后进入熔断，
 *       期间调度器不再下发任务；</li>
 *   <li>熔断不影响任务自身状态：任务退回待执行，重试次数不再增加，等环境恢复后继续；</li>
 *   <li>任意一次采集成功（保存到数据或完成整轮）会清零计数并解除熔断。</li>
 * </ul>
 *
 * <p>没有这层保护时，崩溃环境下每个任务会以 5 分钟一轮的速度持续失败，
 * 30 次重试很快耗尽，任务被永久置为失败——这是之前"任务莫名其妙全挂"的成因之一。</p>
 */
public final class DeviceHealthGuard {
    private static final Logger logger = Logger.getLogger(DeviceHealthGuard.class.getName());

    private static final long MINUTE = 60_000L;

    /** 触发熔断的连续失败次数。 */
    private static volatile int crashThreshold = 3;
    /** 熔断时长，默认 15 分钟。 */
    private static volatile long pauseMs = 15 * MINUTE;

    private static final Map<String, Integer> streaks = new ConcurrentHashMap<>();
    private static volatile long pausedUntil = 0L;
    private static volatile String pauseReason = "";

    private DeviceHealthGuard() {
    }

    public static synchronized void configure(int threshold, long pauseSeconds) {
        if (threshold > 0) crashThreshold = threshold;
        if (pauseSeconds > 0) pauseMs = pauseSeconds * 1000L;
        logger.info("设备熔断配置: 连续失败 " + crashThreshold + " 次后暂停 " + pauseMs / 1000 + "s");
    }

    /** 记一次设备级失败（抖音崩溃、首页未就绪、设备离线）。 */
    public static void recordFailure(String deviceId, String detail) {
        if (deviceId == null || deviceId.isBlank()) return;
        int streak;
        synchronized (DeviceHealthGuard.class) {
            streak = streaks.merge(deviceId, 1, Integer::sum);
            if (streak >= crashThreshold) {
                pausedUntil = System.currentTimeMillis() + pauseMs;
                pauseReason = deviceId + " 连续 " + streak + " 次失败：" + detail;
                streaks.put(deviceId, 0);
                logger.warning("设备熔断：暂停下发采集任务 " + pauseMs / 1000 + "s（" + pauseReason + "）");
            }
        }
    }

    /** 记一次成功，清零该设备的连续失败计数并解除熔断。 */
    public static void recordSuccess(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) return;
        synchronized (DeviceHealthGuard.class) {
            streaks.remove(deviceId);
            if (System.currentTimeMillis() < pausedUntil) {
                pausedUntil = 0L;
                pauseReason = "";
                logger.info("设备恢复：解除熔断 device=" + deviceId);
            }
        }
    }

    public static synchronized boolean isPaused() {
        return System.currentTimeMillis() < pausedUntil;
    }

    public static synchronized long pauseRemainingMs() {
        return Math.max(0L, pausedUntil - System.currentTimeMillis());
    }

    public static synchronized String pauseReason() {
        return pauseReason;
    }
}
