package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import java.util.*;
import java.util.regex.*;

/** Read only the requested publisher's exact counter, never recommendations. */
final class TikTokProfileStats {
    record Count(long value,String source,boolean capped) {
        Count(long value,String source){this(value,source,false);}
    }
    static Optional<Count> parse(String html,String username) {
        String expected=TikTokIdentity.username(username);
        Matcher scripts=Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script\\s*>").matcher(html);
        while(scripts.find()) {
            String attributes=scripts.group(1);
            try {
                if(Pattern.compile("(?i)\\bid\\s*=\\s*['\"]__UNIVERSAL_DATA_FOR_REHYDRATION__['\"]").matcher(attributes).find()) {
                    JSONObject root=JSON.parseObject(scripts.group(2)),scope=root.getJSONObject("__DEFAULT_SCOPE__");
                    JSONObject detail=(scope==null?root:scope).getJSONObject("webapp.user-detail");
                    if(detail==null || detail.getIntValue("statusCode")!=0)continue;
                    JSONObject info=detail.getJSONObject("userInfo");
                    if(info==null || !owner(info.getJSONObject("user"),expected))continue;
                    OptionalLong count=counter(info.getJSONObject("statsV2"));
                    if(count.isEmpty())count=counter(info.getJSONObject("stats"));
                    if(count.isPresent())return Optional.of(new Count(count.getAsLong(),"device_web_profile"));
                } else if(Pattern.compile("(?i)\\bid\\s*=\\s*['\"]SIGI_STATE['\"]").matcher(attributes).find()) {
                    JSONObject module=JSON.parseObject(scripts.group(2)).getJSONObject("UserModule");
                    if(module==null)continue;
                    JSONObject users=module.getJSONObject("users"),stats=module.getJSONObject("stats");
                    if(users==null || stats==null)continue;
                    for(String key:users.keySet()) {
                        if(!owner(users.getJSONObject(key),expected))continue;
                        OptionalLong count=counter(stats.getJSONObject(key));
                        if(count.isPresent())return Optional.of(new Count(count.getAsLong(),"device_web_profile_legacy"));
                    }
                }
            }catch(RuntimeException ignored){ /* Missing or changed markup is an unavailable count. */ }
        }
        return Optional.empty();
    }
    private static boolean owner(JSONObject user,String expected) {return user!=null && expected.equalsIgnoreCase(user.getString("uniqueId"));}
    private static OptionalLong counter(JSONObject stats) {
        if(stats==null)return OptionalLong.empty();
        String value=stats.getString("videoCount");
        return value!=null && value.matches("[0-9]{1,18}")?OptionalLong.of(Long.parseLong(value)):OptionalLong.empty();
    }
}
