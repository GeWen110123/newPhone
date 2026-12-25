package com.phone.adb;

import org.w3c.dom.*;
import java.util.*;
import java.util.regex.*;

final class TikTokLocationUi {
    private TikTokLocationUi() { }
    static boolean id(Element node,String... names){return Arrays.stream(names).anyMatch(name->node.getAttribute("resource-id").endsWith(":id/"+name));}
    static int[] bounds(Element node){Matcher m=Pattern.compile("\\[(-?\\d+),(-?\\d+)]\\[(-?\\d+),(-?\\d+)]").matcher(node.getAttribute("bounds"));return m.matches()?new int[]{Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2)),Integer.parseInt(m.group(3)),Integer.parseInt(m.group(4))}:new int[4];}
    static boolean named(TikTokUi ui,String expected){return ui.nodes().stream().anyMatch(n->id(n,"lwx","kd1","poi_name","place_name") && TikTokLocationIdentity.matches(TikTokUi.label(n),expected) && bounds(n)[1]<350);}
    static boolean overview(TikTokUi ui,String expected){return named(ui,expected) && (!ui.byId("lue","place_address").isBlank() || !ui.byId("lxq","place_rating").isBlank());}
    static Map<String,Object> profile(TikTokUi ui,String expected){
        if(!overview(ui,expected))throw new IllegalStateException("尚未确认目标 TikTok 地点详情: "+expected);
        Map<String,Object> info=new LinkedHashMap<>();
        String title=ui.nodes().stream().filter(n->id(n,"lwx","poi_name","place_name") && TikTokLocationIdentity.matches(TikTokUi.label(n),expected)).map(TikTokUi::label).findFirst().orElse(TikTokLocationIdentity.query(expected));
        String region=ui.byId("lue","place_address");
        info.put("id",TikTokLocationIdentity.key(expected));info.put("platform","tiktok");info.put("target_type","location");
        info.put("address",title);info.put("nickname",title);info.put("region",region);info.put("location_address",region);
        info.put("score",ui.byId("lxq","place_rating"));
        Matcher reviews=Pattern.compile("(?i)([0-9,]+)\\s*(?:reviews?|条?评价)").matcher(ui.byId("lxl","reviews_count"));
        info.put("comments_count",reviews.find()?reviews.group(1).replace(",",""):"-1");
        info.put("works_count","-1");info.put("works_count_source","posts_total_not_displayed");
        String category=ui.byId("place_category","poi_category");
        if(category.isBlank()) {
            int addressTop=ui.nodes().stream().filter(n->id(n,"lue")).mapToInt(n->bounds(n)[1]).findFirst().orElse(Integer.MAX_VALUE);
            int scoreBottom=ui.nodes().stream().filter(n->id(n,"lxq")).mapToInt(n->bounds(n)[3]).findFirst().orElse(0);
            category=ui.nodes().stream().filter(n->bounds(n)[1]>scoreBottom+25 && bounds(n)[3]<=addressTop && !id(n,"lwc","k3d"))
                    .map(TikTokUi::label).filter(s->!s.isBlank() && !s.matches("[0-9.,]+") && !Set.of("More","更多").contains(s)).findFirst().orElse("");
        }
        info.put("category",category);info.put("collected_at",java.time.Instant.now().toString());return info;
    }
    static List<Element> posts(TikTokUi ui){return ui.nodes().stream().filter(n->id(n,"qqq","poi_post","place_post"))
            .sorted(Comparator.comparingInt((Element n)->bounds(n)[1]).thenComparingInt(n->bounds(n)[0])).toList();}
    static boolean videoAt(TikTokUi ui,String place){return ui.videoPage() && ui.nodes().stream().anyMatch(n->id(n,"sbh","poi_name","video_location") && TikTokLocationIdentity.matches(TikTokUi.label(n),place));}
    static boolean shortened(String value){return value.matches("(?is).*(?:…|\\.\\.\\.)\\s*(?:more|更多|展开)\\s*$");}
    static List<Map<String,Object>> reviews(TikTokUi ui){
        List<Map<String,Object>> rows=new ArrayList<>();
        for(Element body:ui.nodes()) {
            if(!id(body,"text","review_text") || !(body.getParentNode() instanceof Element card))continue;
            String author="",time="";
            NodeList fields=card.getElementsByTagName("*");
            for(int i=0;i<fields.getLength();i++){Element node=(Element)fields.item(i);if(id(node,"kd1","review_author"))author=TikTokUi.label(node);if(id(node,"dh7","review_date"))time=TikTokUi.label(node);}
            if(author.isBlank() || time.isBlank())continue;
            String content=TikTokUi.label(body);Map<String,Object> row=new LinkedHashMap<>();
            row.put("nickname",author);row.put("time",time);row.put("content",content);row.put("text",content);
            row.put("content_complete",!shortened(content));row.put("star",-1);rows.add(row);
        }
        return rows;
    }
    static String reviewKey(Map<String,Object> row){String text=row.get("content").toString();return row.get("nickname")+"|"+row.get("time")+"|"+text.substring(0,Math.min(40,text.length()));}
}
