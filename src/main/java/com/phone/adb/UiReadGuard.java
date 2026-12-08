package com.phone.adb;

import io.appium.java_client.AppiumDriver;
import io.appium.java_client.MobileElement;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriverException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * 无障碍层级读不到时的兜底。
 *
 * <p>典型报错（2026-12-07 实测于评论者资料采集）：
 * <pre>
 * io.appium.uiautomator2.common.exceptions.UiAutomator2Exception:
 *   Timed out after 37754ms waiting for the root AccessibilityNodeInfo in the active window.
 *   Make sure the active window is not constantly hogging the main UI thread ...
 * </pre>
 * 雷电 9 + 软渲染 + 720x1600 这台模拟器上，抖音主线程被视频解码/首帧渲染占住时，
 * 无障碍服务拿不到窗口根节点，一条 {@code findElements} 就要白等 30~40 秒，然后抛异常。</p>
 *
 * <p>这类异常的性质是"这一瞬间读不到界面"，不是"选择器失效"，更不是"评论区没了"。
 * 之前它一路冒泡，被 {@code fetchAllComments} 的兜底 catch 当成"评论采集中断"，
 * 这个视频的评论就白采了，下一轮还要从头再滚一遍。
 * 这里统一降级：读不到就当"这次没读到"，返回空结果，由上层按"状态未知"处理；
 * 连续 {@value #TRIP_LIMIT} 次都读不到才判定设备侧卡死，抛
 * {@link DouyinNotReadyException} 让服务层做 force-stop + 重启恢复。</p>
 */
public final class UiReadGuard {

    private static final Logger LOG = Logger.getLogger(UiReadGuard.class.getName());

    /** 连续多少次读不到界面就判定设备卡死。单次代价约 30~40 秒，3 次已经够说明问题。 */
    private static final int TRIP_LIMIT = 3;

    private static final AtomicInteger CONSECUTIVE = new AtomicInteger();

    private UiReadGuard() {
    }

    /** 是否是"无障碍根节点读不到"这一类瞬时故障。 */
    public static boolean isUnreadable(Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message == null) continue;
            if (message.contains("root AccessibilityNodeInfo")) return true;
            if (message.contains("UiAutomator2Exception") && message.contains("Timed out")) return true;
            if (message.contains("instrumentation process is not running")) return true;
        }
        return false;
    }

    /** 成功读到界面一次，清空连续计数。 */
    public static void recordReadable() {
        CONSECUTIVE.set(0);
    }

    public static int consecutiveUnreadable() {
        return CONSECUTIVE.get();
    }

    /**
     * 读一次界面，读不到时返回空列表而不是抛异常。
     *
     * <p>只吞"无障碍读不到"这一类；选择器语法错误、会话失效等真故障照旧抛出，
     * 免得把配置问题伪装成"页面上没有这个元素"。</p>
     */
    public static List<MobileElement> findElements(AppiumDriver<MobileElement> driver, By by, String what) {
        try {
            List<MobileElement> found = driver.findElements(by);
            recordReadable();
            return found;
        } catch (WebDriverException e) {
            if (!isUnreadable(e)) throw e;
            int times = CONSECUTIVE.incrementAndGet();
            LOG.warning("界面读取超时（连续第 " + times + " 次，无障碍根节点读不到）：" + what);
            if (times >= TRIP_LIMIT) {
                CONSECUTIVE.set(0);
                throw new DouyinNotReadyException("无障碍连续 " + times + " 次读不到界面（"
                        + what + "），抖音主线程疑似卡死，重启后重试", e);
            }
            return new ArrayList<>();
        }
    }

    /** 单个元素查询，读不到时返回 null。 */
    public static MobileElement findElement(AppiumDriver<MobileElement> driver, By by, String what) {
        List<MobileElement> found = findElements(driver, by, what);
        return found.isEmpty() ? null : found.get(0);
    }

    /**
     * 导航类动作（back、tap）的兜底：读不到界面时这些动作同样会抛同一个异常。
     * 返回是否执行成功，失败只记日志，不让异常把整轮采集带崩。
     */
    public static boolean runQuietly(Runnable action, String what) {
        try {
            action.run();
            recordReadable();
            return true;
        } catch (WebDriverException e) {
            if (!isUnreadable(e)) throw e;
            int times = CONSECUTIVE.incrementAndGet();
            LOG.warning("界面读取超时（连续第 " + times + " 次）：" + what + "，已跳过该动作");
            if (times >= TRIP_LIMIT) {
                CONSECUTIVE.set(0);
                throw new DouyinNotReadyException("无障碍连续 " + times + " 次读不到界面（"
                        + what + "），抖音主线程疑似卡死，重启后重试", e);
            }
            return false;
        }
    }
}
