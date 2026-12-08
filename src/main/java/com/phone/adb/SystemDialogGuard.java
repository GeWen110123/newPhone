package com.phone.adb;

import io.appium.java_client.AppiumDriver;
import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.By;

import java.util.List;
import java.util.logging.Logger;

/**
 * 系统权限弹窗兜底。
 *
 * <p>实测坑：采集途中抖音会突然弹"允许"抖音"访问您设备上的照片、媒体内容和文件吗？"，
 * 整页被系统对话框盖住——评论区检测、播放控件检测全部失败，看起来像"评论区恢复失败"，
 * 实际只是弹窗挡着（诊断快照 no_comment_restore_*.xml 里只有允许/拒绝两个节点）。</p>
 */
final class SystemDialogGuard {
    private static final Logger LOG = Logger.getLogger(SystemDialogGuard.class.getName());

    /** Android 9 及以下叫 packageinstaller，10 起叫 permissioncontroller。 */
    static final String[] DIALOG_PACKAGES = {
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
    };

    private static final String[] ALLOW_XPATHS = {
            "//*[@resource-id='com.android.permissioncontroller:id/permission_allow_button']",
            "//*[@resource-id='com.android.packageinstaller:id/permission_allow_button']",
            "//*[@text='允许' or @content-desc='允许']",
            "//*[@text='仅在使用中允许' or @content-desc='仅在使用中允许']",
            "//*[@text='始终允许' or @content-desc='始终允许']",
            "//*[@text='确定' or @content-desc='确定']"
    };

    private SystemDialogGuard() {
    }

    static boolean isPermissionDialogPackage(String pkg) {
        if (pkg == null) return false;
        for (String candidate : DIALOG_PACKAGES) {
            if (pkg.startsWith(candidate)) return true;
        }
        return false;
    }

    /**
     * 检测并点掉系统权限弹窗。
     *
     * @return true 表示确实处理了一个弹窗（调用方应重新判断页面状态）
     */
    static boolean dismiss(AppiumDriver<MobileElement> driver) {
        try {
            String pkg = currentPackage(driver);
            boolean dialog = isPermissionDialogPackage(pkg);
            if (!dialog) {
                // 包名拿不到时的兜底：同时存在"允许"和"拒绝"两个按钮，基本就是权限弹窗。
                dialog = hasDisplayed(driver, "//*[@text='允许' or @content-desc='允许']")
                        && hasDisplayed(driver, "//*[@text='拒绝' or @content-desc='拒绝']");
            }
            if (!dialog) return false;
            for (String xpath : ALLOW_XPATHS) {
                for (MobileElement button : driver.findElements(By.xpath(xpath))) {
                    if (!button.isDisplayed()) continue;
                    button.click();
                    Thread.sleep(1200);
                    LOG.info("已处理系统权限弹窗: " + pkg);
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.fine("处理系统弹窗失败: " + e.getMessage());
        }
        return false;
    }

    private static String currentPackage(AppiumDriver<MobileElement> driver) {
        try {
            if (driver instanceof AndroidDriver) return ((AndroidDriver<?>) driver).getCurrentPackage();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean hasDisplayed(AppiumDriver<MobileElement> driver, String xpath) {
        try {
            List<MobileElement> elements = driver.findElements(By.xpath(xpath));
            for (MobileElement element : elements) {
                if (element.isDisplayed()) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }
}
