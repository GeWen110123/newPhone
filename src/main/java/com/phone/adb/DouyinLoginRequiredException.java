package com.phone.adb;

import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.By;

public final class DouyinLoginRequiredException extends IllegalStateException {
    static final By SEARCH_LOGIN_NOTICE = By.xpath("//*[@package='com.ss.android.ugc.aweme'"
            + " and (@text='请登录后重试' or @text='登录后可体验完整搜索功能'"
            + " or @content-desc='请登录后重试' or @content-desc='登录后可体验完整搜索功能')]");

    public DouyinLoginRequiredException() {
        super("抖音搜索需要登录，请在执行设备上登录抖音后重试");
    }

    static void checkSearchResults(AndroidDriver<?> driver) {
        if (driver.findElements(SEARCH_LOGIN_NOTICE).stream().anyMatch(element -> element.isDisplayed())) {
            throw new DouyinLoginRequiredException();
        }
    }
}
