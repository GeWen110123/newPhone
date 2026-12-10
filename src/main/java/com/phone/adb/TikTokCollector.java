package com.phone.adb;

import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.remote.DesiredCapabilities;
import org.openqa.selenium.remote.http.HttpClient;

import java.io.IOException;
import java.net.URL;
import java.time.Duration;

/** TikTok 专用会话；端口和应用参数不写回抖音的全局配置。 */
public class TikTokCollector {
    public DesiredCapabilities capabilities(String serial) {
        if (!DeviceProfiles.isTikTok(serial)) throw new IllegalArgumentException("设备未配置为 TikTok: " + serial);
        DesiredCapabilities caps = new DesiredCapabilities();
        caps.setCapability("platformName", "Android");
        // 当前蓝叠 5.22 / Android 9 在安装无应用名称的 UIA2 test APK 时会导致 HD-Player 崩溃。
        // UiAutomator1 通过 ADB 推送 bootstrap JAR，不安装该 APK；仅作用于 TikTok 会话。
        String automation = AndroidCollector.setting("TIKTOK_AUTOMATION_NAME", "UiAutomator1");
        caps.setCapability("automationName", automation);
        caps.setCapability("deviceName", serial);
        caps.setCapability("udid", serial);
        caps.setCapability("appPackage", DeviceProfiles.appPackage(serial));
        caps.setCapability("appActivity", AndroidCollector.setting("TIKTOK_APP_ACTIVITY", "com.ss.android.ugc.aweme.splash.SplashActivity"));
        caps.setCapability("noReset", true);
        caps.setCapability("autoLaunch", false);
        caps.setCapability("dontStopAppOnReset", true);
        caps.setCapability("suppressKillServer", true);
        caps.setCapability("skipUnlock", true);
        caps.setCapability("ignoreHiddenApiPolicyError", true);
        caps.setCapability("newCommandTimeout", 300);
        caps.setCapability("adbExecTimeout", 60000);
        caps.setCapability("uiautomator2ServerLaunchTimeout", 60000);
        caps.setCapability("adbPort", Integer.parseInt(AndroidCollector.setting("ADB_SERVER_PORT", "5037")));
        caps.setCapability("systemPort", Integer.parseInt(AndroidCollector.setting("TIKTOK_SYSTEM_PORT", "8227")));
        caps.setCapability("bootstrapPort", Integer.parseInt(AndroidCollector.setting("TIKTOK_BOOTSTRAP_PORT", "4728")));
        caps.setCapability("skipDeviceInitialization", true);
        caps.setCapability("disableAndroidWatchers", true);
        if (Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_SKIP_SERVER_INSTALLATION", "false"))) {
            caps.setCapability("skipServerInstallation", true);
            caps.setCapability("skipDeviceInitialization", true);
        }
        return caps;
    }

    public AndroidDriver<MobileElement> connect(String serial) throws IOException, InterruptedException {
        if (!AndroidCollector.current().isOnline(serial)) throw new IOException("TikTok 设备离线或未授权: " + serial);
        String endpoint = AndroidCollector.setting("TIKTOK_APPIUM_URL", "http://127.0.0.1:4727/wd/hub");
        HttpClient.Factory delegate = HttpClient.Factory.createDefault();
        HttpClient.Factory bounded = new HttpClient.Factory() {
            public HttpClient.Builder builder() {
                return delegate.builder().connectionTimeout(Duration.ofSeconds(15)).readTimeout(Duration.ofSeconds(
                        Integer.parseInt(AndroidCollector.setting("TIKTOK_COMMAND_TIMEOUT_SECONDS", "45"))));
            }
            public void cleanupIdleClients() { delegate.cleanupIdleClients(); }
        };
        AndroidDriver<MobileElement> driver = new AndroidDriver<>(new URL(endpoint), bounded, capabilities(serial));
        try {
            driver.setSetting("waitForIdleTimeout", 200);
            driver.manage().timeouts().implicitlyWait(0, java.util.concurrent.TimeUnit.SECONDS);
            return driver;
        } catch (RuntimeException e) {
            try { driver.quit(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }
}
