package com.phone.adb;

import io.appium.java_client.MobileElement;
import org.openqa.selenium.By;

import java.util.List;

/**
 * 抖音在模拟器（x86 软件渲染 + ARM 兼容层）上运行搜索结果页等重页面时偶发 ANR，
 * 弹出"应用没有响应"系统对话框后整个 UI 冻结，Appium 所有 findElements 返回空。
 * 在采集循环关键点调用 {@link #recover}，检测到 ANR 弹窗时点击"等待"按钮让应用继续，
 * 避免整轮采集报废。
 *
 * <p>另一种更严重的情况是"抖音屡次停止运行"（崩溃对话框，没有"等待"可点），
 * 应用已经被系统杀死。这种状态下继续找元素只会返回空，最终被上层误报成
 * "搜不到账号"；因此这里直接交给 {@link DouyinAppCrashedException#check} 中止本轮。</p>
 */
public final class AnrGuard {
    private AnrGuard() { }

    /** ANR 系统对话框上的"等待"按钮（resource-id 稳定，android 包）。 */
    static final String ANR_WAIT_BTN = "//*[@resource-id='android:id/aerr_wait']"
            + " | //*[@clickable='true' and (@text='等待' or @content-desc='等待' or @text='Wait')]";

    /**
     * 下拉通知面板的锚点。
     *
     * <p>面板展开后会抢走窗口焦点（`dumpsys window` 里是 `mCurrentFocus=null` 或 `StatusBar`），
     * 之后所有点击和输入都落在面板上并被系统拒绝，Appium 报
     * `InvalidElementStateException: Unable to perform W3C actions`。
     * 更坑的是 ANR 对话框会被面板盖住，{@link #recover} 找不到"等待"按钮，
     * 于是误判成"没弹窗"继续往下跑（2026-12-03 实测：搜索页 ANR + 通知栏被拉下，
     * 任务直接失败）。</p>
     */
    static final String NOTIFICATION_SHADE = "//*[@resource-id='com.android.systemui:id/notification_stack_scroller']"
            + " | //*[@resource-id='com.android.systemui:id/status_bar_expanded']"
            + " | //*[@resource-id='com.android.systemui:id/quick_settings_panel']";

    /**
     * 收起下拉的通知面板。返回 true 表示确实收起了。
     *
     * <p>用 back 键收起（Android 对通知面板的标准返回行为），比上滑手势稳，
     * 不会误触面板里的快捷开关。</p>
     */
    static boolean collapseNotificationShade(io.appium.java_client.AppiumDriver<MobileElement> driver) {
        try {
            boolean expanded = driver.findElements(By.xpath(NOTIFICATION_SHADE)).stream()
                    .anyMatch(MobileElement::isDisplayed);
            if (!expanded) return false;
            driver.navigate().back();
            Thread.sleep(1200);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 检测并恢复系统弹窗。
     *
     * @return true 表示检测到 ANR 并已点击"等待"；false 表示没有弹窗
     * @throws DouyinAppCrashedException 屏幕上是"屡次停止运行"崩溃对话框（应用已死）
     */
    public static boolean recover(io.appium.java_client.AppiumDriver<MobileElement> driver) {
        try {
            // 通知面板会盖住 ANR 对话框并抢走焦点，必须先收起来再找"等待"按钮。
            collapseNotificationShade(driver);
            // 崩溃对话框没有"等待"按钮，必须先判定，否则会当成"没弹窗"继续往下跑
            DouyinAppCrashedException.check(driver);
            List<MobileElement> waitBtns = driver.findElements(By.xpath(ANR_WAIT_BTN));
            if (waitBtns.isEmpty()) return false;
            waitBtns.get(0).click();
            Thread.sleep(3000);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (DouyinAppCrashedException e) {
            throw e;
        } catch (Exception ignored) {
            return false;
        }
    }
}
