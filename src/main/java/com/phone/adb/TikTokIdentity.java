package com.phone.adb;

import java.util.Locale;
import java.util.UUID;

/** 旧表没有 platform 字段，用命名空间避免跨平台覆盖。 */
public final class TikTokIdentity {
    private TikTokIdentity() {}

    public static String username(String input) {
        if (input == null) throw new IllegalArgumentException("TikTok 用户名不能为空");
        String value = input.trim();
        if (value.startsWith("tiktok:")) value = value.substring(7);
        if (value.startsWith("@")) value = value.substring(1);
        if (!value.matches("[A-Za-z0-9_.]{1,24}")) throw new IllegalArgumentException("无效的 TikTok 用户名: " + input);
        return value.toLowerCase(Locale.ROOT);
    }

    public static String accountKey(String username) { return "tiktok:" + username(username); }

    public static String videoKey(String id) {
        if (id == null || !id.matches("(?:[0-9]{10,30}|local-[a-f0-9]{32})")) throw new IllegalArgumentException("未确认 TikTok 视频 ID");
        return "tiktok:" + id;
    }

    public static String localVideoId() { return "local-" + UUID.randomUUID().toString().replace("-", ""); }
}
