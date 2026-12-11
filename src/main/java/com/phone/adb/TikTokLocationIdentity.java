package com.phone.adb;

import java.text.Normalizer;

/** Location names are not usernames; keep their own namespace and display spelling. */
public final class TikTokLocationIdentity {
    private TikTokLocationIdentity() { }
    public static String name(String input) {
        if(input==null)throw new IllegalArgumentException("TikTok 地点不能为空");
        String value=input.trim();
        if(value.startsWith("tiktok:place:"))value=value.substring(13);
        else if(value.startsWith("tiktok:"))value=value.substring(7);
        value=Normalizer.normalize(value,Normalizer.Form.NFKC).trim();
        if(value.isBlank() || value.length()>180 || value.codePoints().anyMatch(Character::isISOControl))throw new IllegalArgumentException("无效的 TikTok 地点名称");
        return value;
    }
    public static String query(String value){String name=name(value),query=name.substring(name.lastIndexOf('|')+1).trim();if(query.isBlank())throw new IllegalArgumentException("地点名称不能为空");return query;}
    public static String key(String value){return "tiktok:place:"+name(value);}
    public static boolean matches(String first,String second){return first!=null && !first.isBlank() && name(first).equalsIgnoreCase(query(second));}
}
