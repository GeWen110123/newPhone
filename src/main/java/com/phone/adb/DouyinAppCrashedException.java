package com.phone.adb;

import io.appium.java_client.AppiumDriver;
import org.openqa.selenium.By;

/**
 * 抖音进程已经崩溃：屏幕上是系统「抖音屡次停止运行」对话框。
 *
 * <p>要和 ANR（「应用没有响应」，带"等待"按钮）区分开：崩溃对话框只有"应用信息 / 关闭应用"，
 * 说明进程已被系统判定为反复崩溃并杀死，此时页面层级里全是 android 包的对话框节点，
 * 后续任何查找都只会返回空。若不在这里中止，上层会依次误报成
 * "用户分类Tab未找到" → "未能验证进入主页" → "搜索结果未识别到目标抖音号"，
 * 把一次环境崩溃伪装成"账号搜不到"。</p>
 *
 * <p>本机（雷电 9 + arm64 版抖音 39.3.0）的典型触发点是 libhoudini 翻译层的
 * {@code vod_st_man} 播放器线程 SIGSEGV（{@code fault addr 0x662b0}），
 * 用 {@code adb logcat -b crash} 可以直接看到。</p>
 */
public final class DouyinAppCrashedException extends IllegalStateException {

    private static final By CRASH_TITLE = By.xpath("//*[@resource-id='android:id/alertTitle'"
            + " and (contains(@text,'屡次停止运行') or contains(@text,'频繁停止')"
            + " or contains(@text,'keeps stopping') or contains(@text,'has stopped'))]");

    /** 只点"关闭应用"；绝不能点"应用信息"，那会跳进系统设置页并污染后续步骤。 */
    private static final By CLOSE_APP_BTN = By.xpath("//*[@resource-id='android:id/aerr_close']"
            + " | //*[@clickable='true' and (@text='关闭应用' or @text='Close app')]");

    public DouyinAppCrashedException(String stage) {
        super("抖音已崩溃（系统提示\"屡次停止运行\"）"
                + (stage == null || stage.isBlank() ? "" : "，发生位置：" + stage)
                + "，本轮放弃采集；请重启抖音/模拟器后重试");
    }

    /** 屏幕上是崩溃对话框时，关掉对话框并抛出；否则什么都不做。 */
    public static void check(AppiumDriver<?> driver) {
        check(driver, null);
    }

    /**
     * @param stage 出问题的环节，写进异常消息便于定位（如"搜索提交后"）
     */
    public static void check(AppiumDriver<?> driver, String stage) {
        java.util.List<? extends org.openqa.selenium.WebElement> titles;
        try {
            titles = driver.findElements(CRASH_TITLE);
        } catch (RuntimeException e) {
            // 会话已断开：交给上层按真实异常处理，不要在这里掩盖成"崩溃"
            return;
        }
        if (titles.isEmpty()) return;

        try {
            var buttons = driver.findElements(CLOSE_APP_BTN);
            if (!buttons.isEmpty()) {
                buttons.get(0).click();
                Thread.sleep(1500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // 点不掉也无所谓：异常照抛，下一轮 startDouyin() 会重新拉起抖音
        }
        throw new DouyinAppCrashedException(stage);
    }

    /** 页面源码/日志里出现崩溃对话框时也能判定（拿不到 driver 的场景，如诊断落盘）。 */
    static boolean looksLikeCrashDialog(String pageSource) {
        return pageSource != null
                && (pageSource.contains("屡次停止运行") || pageSource.contains("aerr_close"));
    }
}
