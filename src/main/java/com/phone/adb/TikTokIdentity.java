package com.phone.adb;

import java.util.*;

/** TikTok uses the same raw identifier format as the existing collection tables. */
public final class TikTokIdentity {
    private TikTokIdentity() {}

    public static String unprefixed(String value) {
        if(value==null)return null;
        if(value.startsWith("tiktok:place:"))return value.substring(13);
        return value.startsWith("tiktok:")?value.substring(7):value;
    }

    /** Strip only identifier fields, never user text, URLs, or file paths. */
    public static Map<String,Object> snapshot(Map<String,?> source) {
        Map<String,Object> result=new LinkedHashMap<>();
        Set<String> identifiers=Set.of("id","uid","raw_id","user_uid","user_douyin","douyin_id","author","place_key");
        source.forEach((key,value)->result.put(key,identifiers.contains(key) && value instanceof String text?unprefixed(text):snapshotValue(value)));
        return result;
    }
    private static Object snapshotValue(Object value) {
        if(value instanceof Map<?,?> map) {
            Map<String,Object> fields=new LinkedHashMap<>();map.forEach((key,item)->fields.put(key.toString(),item));return snapshot(fields);
        }
        if(value instanceof Collection<?> list)return list.stream().map(TikTokIdentity::snapshotValue).toList();
        return value;
    }

    public static String username(String input) {
        if (input == null) throw new IllegalArgumentException("TikTok 用户名不能为空");
        String value = input.trim();
        if (value.startsWith("tiktok:")) value = value.substring(7);
        if (value.startsWith("@")) value = value.substring(1);
        if (!value.matches("[A-Za-z0-9_.]{1,24}")) throw new IllegalArgumentException("无效的 TikTok 用户名: " + input);
        return value.toLowerCase(Locale.ROOT);
    }

    public static String accountKey(String username) { return username(username); }

    public static String videoKey(String id) {
        if(id!=null && id.startsWith("tiktok:"))id=id.substring(7);
        if (id == null || !id.matches("(?:[0-9]{10,30}|local-[a-f0-9]{32})")) throw new IllegalArgumentException("未确认 TikTok 视频 ID");
        return id;
    }

    public static String localVideoId() { return "local-" + UUID.randomUUID().toString().replace("-", ""); }
}
