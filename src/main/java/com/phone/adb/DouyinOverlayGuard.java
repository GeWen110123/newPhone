package com.phone.adb;

import io.appium.java_client.MobileElement;
import io.appium.java_client.TouchAction;
import io.appium.java_client.AppiumDriver;
import io.appium.java_client.touch.offset.PointOption;
import org.openqa.selenium.By;
import org.openqa.selenium.Rectangle;

import java.util.logging.Logger;

/**
 * 抖音自家营销浮层的兜底（优惠券 / 商城 / 活动弹窗）。
 *
 * <p>实测坑（2026-12-01，账号「君君好物分享」）：进入电商类账号的主页后，抖音会弹一个
 * 整屏浮层 —— 一个 {@code content-desc="关闭"} 的全屏可点击遮罩 + 半屏卡片，
 * 卡片文案是"满足条件后可享，部分优惠即将过期"。它把作品网格完全盖住，
 * 于是 {@code clickFirstVideo} 连续 10 次找不到卡片、坐标兜底也点不中，
 * 最后被报成"未能进入预期采集页面"，任务每 43 分钟重试一次、run_num 涨到 28，
 * 看起来像页面结构变了，实际只是被弹窗挡着。</p>
 *
 * <p>和 {@link SystemDialogGuard}（系统权限弹窗，包名是 permissioncontroller）的区别：
 * 这类浮层的包名仍是 {@code com.ss.android.ugc.aweme}，只能靠"整屏可点击的关闭遮罩"来识别。</p>
 */
final class DouyinOverlayGuard {
    private static final Logger LOG = Logger.getLogger(DouyinOverlayGuard.class.getName());

    /** 整屏可点击的"关闭"遮罩；普通控件里的"关闭"（如搜索框的 X）不会整屏铺满。 */
    static final String CLOSE_MASK_XPATH =
            "//*[@package='com.ss.android.ugc.aweme' and (@content-desc='关闭' or @text='关闭')"
                    + " and @clickable='true']";

    private DouyinOverlayGuard() {
    }

    /**
     * 检测并关闭抖音营销浮层。
     *
     * @return true 表示确实识别到浮层并已尝试关闭（调用方应重新判断页面状态）
     */
    static boolean dismiss(AppiumDriver<MobileElement> driver) {
        try {
            if (!isMasked(driver)) return false;
            int width = driver.manage().window().getSize().getWidth();
            int height = driver.manage().window().getSize().getHeight();
            // 先点卡片上方的遮罩空白区：抖音的浮层卡片通常从屏幕 20% 高度往下铺，
            // 点中心可能命中"立即领取"跳到商城，所以只点顶部这条。
            new TouchAction<>(driver).tap(PointOption.point(width / 2, (int) (height * 0.06))).perform();
            Thread.sleep(1200);
            if (!isMasked(driver)) {
                LOG.info("已关闭抖音营销浮层（点遮罩）");
                return true;
            }
            // 遮罩铺满整屏（点哪都算点卡片）时退回按键：抖音浮层都响应 back。
            driver.navigate().back();
            Thread.sleep(1200);
            boolean gone = !isMasked(driver);
            LOG.info(gone ? "已关闭抖音营销浮层（back）" : "抖音营销浮层仍在，本轮可能无法进入作品区");
            return gone;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            LOG.fine("处理抖音营销浮层失败: " + e.getMessage());
            return false;
        }
    }

    /** 屏幕上是否存在整屏可点击的"关闭"遮罩。 */
    static boolean isMasked(AppiumDriver<MobileElement> driver) {
        try {
            int width = driver.manage().window().getSize().getWidth();
            int height = driver.manage().window().getSize().getHeight();
            for (MobileElement close : driver.findElements(By.xpath(CLOSE_MASK_XPATH))) {
                if (!close.isDisplayed()) continue;
                Rectangle box = close.getRect();
                if (box.getWidth() >= width * 0.9 && box.getHeight() >= height * 0.9) return true;
            }
        } catch (RuntimeException ignored) {
            // 读不到页面就按"没有浮层"处理，交给调用方原有的失败路径
        }
        return false;
    }
}
