package com.phone.adb;

/**
 * 抖音没能回到可操作的首页：进程卡在启动闪屏、无障碍层级读不到、或停在其它页面。
 *
 * <p>典型症状是 Appium 返回
 * {@code unknown error ... Timed out after 15505ms waiting for the root AccessibilityNodeInfo in the active window}。
 * 此时屏幕上是系统的启动闪屏窗口（{@code Splash Screen com.ss.android.ugc.aweme}），
 * 抖音还没有绘制首帧，因此无障碍树里一个节点都没有 —— 这不是"选择器失效"，
 * 而是应用还没起来或已经卡死。</p>
 *
 * <p>本机（雷电 9 + arm64 版抖音）最常见的成因是 libhoudini 翻译层里
 * {@code vod_st_man} 播放器线程 SIGSEGV，进程被杀后停在闪屏/桌面；
 * 也有主线程被视频解码拖住、长时间不出首帧的情况，用
 * {@code adb logcat -b crash} 和 {@code adb shell dumpsys window windows | grep Splash} 可确认。</p>
 */
public class DouyinNotReadyException extends IllegalStateException {

    public DouyinNotReadyException(String message) {
        super(message);
    }

    public DouyinNotReadyException(String message, Throwable cause) {
        super(message, cause);
    }
}
