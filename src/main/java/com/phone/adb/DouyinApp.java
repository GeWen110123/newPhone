package com.phone.adb;

import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriverException;

import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

final class DouyinApp {
    private static final Logger LOG = Logger.getLogger(DouyinApp.class.getName());
    private static final By HOME_TAB = By.xpath(
            "//*[@text='首页' or @content-desc='首页' or starts-with(@content-desc,'首页，')]");
    private static final By COMMENT_PANEL = By.xpath(
            "//*[@text='放大评论区' or contains(@content-desc,'放大评论区') "
                    + "or starts-with(@text,'发条评论') or starts-with(@text,'说点什么')]");
    private static final By SEARCH_NETWORK_ERROR = By.xpath(
            "//*[@text='网络错误' or @text='当前无网络，请检查后重试'"
                    + " or contains(@text,'网络错误') or contains(@text,'-20013')]");
    /**
     * 「今日搜索次数已达上限」——抖音对当日搜索配额的硬限制。
     * 实测文案：您今日的搜索次数已达上限(-40001)。
     */
    private static final By SEARCH_DAILY_LIMIT = By.xpath(
            "//*[contains(@text,'搜索次数已达上限') or contains(@text,'次数已达上限')"
                    + " or contains(@text,'-40001')]");
    private static final By SEARCH_REFRESH = By.xpath("//*[@text='刷新' and @clickable='true']");

    private DouyinApp() {}

    static boolean openHome(AndroidDriver<?> driver) {
        String appPackage = AndroidCollector.setting("DOUYIN_APP_PACKAGE", "com.ss.android.ugc.aweme");
        String deviceId = udid(driver);
        // 崩溃对话框会把整个页面层级顶掉，此时任何查找都只能返回空，先判定再谈首页。
        DouyinAppCrashedException.check(driver, "启动抖音");

        Probe probe = new Probe();
        try {
            boolean foreground = appPackage.equals(driver.getCurrentPackage());
            if (foreground && probe.isHome(driver)) return true;
            for (int i = 0; foreground && i < 3; i++) {
                driver.navigate().back();
                Thread.sleep(800);
                foreground = appPackage.equals(driver.getCurrentPackage());
                if (foreground && probe.isHome(driver)) return true;
            }
            AndroidCollector.current().launchApp(deviceId, appPackage, foreground);
            if (probe.awaitHome(driver, appPackage)) return true;
            // am start 只会把已有任务带到前台：上次停在评论区/私信/作品页时不会回到首页。
            // 冷启动一次（force-stop + MainActivity）通常就能恢复干净的首页。
            LOG.warning("首次启动未进入首页，冷启动抖音后重试 device=" + deviceId);
            AndroidCollector.current().launchApp(deviceId, appPackage, true);
            if (probe.awaitHome(driver, appPackage)) return true;
            // 冷启动后仍停在内页（例如崩在广告页）：退几层再确认。
            for (int i = 0; i < 3; i++) {
                driver.navigate().back();
                Thread.sleep(800);
                if (probe.awaitHome(driver, appPackage)) return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DouyinNotReadyException("等待抖音首页时采集已取消 device=" + deviceId, e);
        } catch (DouyinAppCrashedException | DouyinNotReadyException e) {
            throw e;
        } catch (Exception e) {
            throw new DouyinNotReadyException("启动抖音失败 device=" + deviceId + "："
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
        // 卡死的抖音会一直占着无障碍根节点，进程不结束下一轮还是同样的超时。
        forceStopQuietly(deviceId, appPackage);
        throw probe.diagnose(deviceId);
    }

    private static String udid(AndroidDriver<?> driver) {
        try {
            Object udid = driver.getCapabilities().getCapability("udid");
            return udid == null ? "" : udid.toString();
        } catch (RuntimeException e) {
            throw new DouyinNotReadyException("Appium 会话不可用：" + e.getMessage(), e);
        }
    }

    private static void forceStopQuietly(String deviceId, String appPackage) {
        if (deviceId == null || deviceId.isBlank()) return;
        try {
            AndroidCollector.current().forceStop(deviceId, appPackage);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.log(Level.FINE, "结束抖音进程失败 device=" + deviceId, e);
        }
    }

    /**
     * 首页探针：顺带记录"界面读不到"的次数。
     *
     * <p>启动闪屏阶段系统只挂了一个 {@code Splash Screen} 窗口，无障碍树里没有根节点，
     * Appium 会直接抛 500（{@code Timed out ... waiting for the root AccessibilityNodeInfo}）
     * 而不是返回空列表。以前这个异常会一路冒到 {@code openHome} 的兜底 catch 里，
     * 导致后面的"退层/冷启动/重启"恢复流程一次都执行不到，任务每轮都在同一句话上失败，
     * 卡死的进程也就一直留着。这里把它降级成"首页不可见"，让恢复流程正常推进。</p>
     */
    private static final class Probe {
        private int checks;
        private int unreadable;

        boolean isHome(AndroidDriver<?> driver) {
            checks++;
            try {
                return driver.findElements(HOME_TAB).stream().anyMatch(element -> element.isDisplayed())
                        && driver.findElements(COMMENT_PANEL).stream().noneMatch(element -> element.isDisplayed());
            } catch (WebDriverException e) {
                unreadable++;
                LOG.log(Level.FINE, "抖音界面暂时读不到（多半停在启动闪屏）", e);
                return false;
            }
        }

        /** 等待抖音进入首页，最多 25 秒。 */
        boolean awaitHome(AndroidDriver<?> driver, String appPackage) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            do {
                Thread.sleep(1000);
                if (appPackage.equals(currentPackage(driver)) && isHome(driver)) return true;
            } while (System.nanoTime() < deadline);
            return false;
        }

        private String currentPackage(AndroidDriver<?> driver) {
            try {
                return driver.getCurrentPackage();
            } catch (WebDriverException e) {
                return "";
            }
        }

        DouyinNotReadyException diagnose(String deviceId) {
            String detail;
            if (checks > 0 && unreadable == checks) {
                detail = "抖音界面始终读不到（无障碍根节点取不到），进程多半卡在启动闪屏或主线程卡死";
            } else if (unreadable > 0) {
                detail = "抖音界面 " + unreadable + "/" + checks + " 次读取超时，进程可能已经卡死";
            } else {
                detail = "抖音没有进入首页（可能停在其它页面、已退出或启动入口不可用）";
            }
            return new DouyinNotReadyException("抖音首页未就绪 device=" + deviceId + "：" + detail
                    + "；已结束抖音进程，本轮放弃采集，等待重试");
        }
    }

    static void ensureSearchNetwork(AndroidDriver<MobileElement> driver) {
        // 配额耗尽要优先判定：此时点"重试/刷新"没有任何意义，只会白白多打一次搜索接口。
        // 抖音用 -40001 明示"今日搜索次数已达上限"，按自然日重置，必须锁到次日。
        if (searchDailyLimitVisible(driver)) {
            SearchGuard.blockUntilNextDay("搜索结果页", "今日搜索次数已达上限(-40001)",
                    "抖音今日搜索次数已达上限，今日不再搜索，等待次日配额重置");
        }
        if (!searchNetworkErrorVisible(driver)) return;
        var refresh = driver.findElements(SEARCH_REFRESH).stream().filter(element -> element.isDisplayed()).findFirst();
        if (refresh.isPresent()) {
            refresh.get().click();
            try {
                Thread.sleep(4000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待搜索结果时采集已取消", e);
            }
        }
        if (searchDailyLimitVisible(driver)) {
            SearchGuard.blockUntilNextDay("搜索结果页", "重试后提示今日搜索次数已达上限(-40001)",
                    "抖音今日搜索次数已达上限，今日不再搜索，等待次日配额重置");
        }
        if (searchNetworkErrorVisible(driver)) {
            // 设备网络正常（首页能播视频）但搜索页报"网络错误(-20013)"。实测这是"当日搜索配额耗尽"
            // 的伪装提示：同一天里抖音会在 -20013 和 -40001 之间来回切。所以单次只冷却 15 分钟
            // （可能是真抖动），当日连续出现则直接锁到次日，不再无意义地反复撞接口。
            SearchGuard.blockOnSearchFailure("搜索结果页", "搜索页持续提示网络错误(-20013)",
                    "抖音搜索页持续报网络错误，已暂停搜索并冷却");
        }
        DouyinLoginRequiredException.checkSearchResults(driver);
        SearchGuard.detectBlocked(driver, "搜索刷新");
    }

    private static boolean searchNetworkErrorVisible(AndroidDriver<?> driver) {
        return driver.findElements(SEARCH_NETWORK_ERROR).stream().anyMatch(element -> element.isDisplayed());
    }

    private static boolean searchDailyLimitVisible(AndroidDriver<?> driver) {
        return driver.findElements(SEARCH_DAILY_LIMIT).stream().anyMatch(element -> element.isDisplayed());
    }
}
