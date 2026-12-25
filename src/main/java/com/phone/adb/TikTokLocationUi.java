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
    static Optional<Element> videoLocation(TikTokUi ui,String place) {
        if(!ui.videoPage())return Optional.empty();
        return ui.nodes().stream().filter(n->!id(n,"desc","video_desc","description")
                        && (id(n,"lyg","sbh","poi_name","video_location","poi_title","location_name")
                        || TikTokUi.label(n).matches("(?is).+[·・•]\\s*(?:View|查看|查看详情)\\s*")))
                .filter(n->TikTokLocationIdentity.matches(locationLabel(TikTokUi.label(n)),place)).findFirst();
    }
    static String locationLabel(String label) {
        return label.replaceAll("[\\p{Cf}]","").split("\\R",2)[0]
                .replaceFirst("(?i)\\s*[·・•]\\s*(?:View|查看|查看详情)\\s*$","").trim();
    }
    static boolean videoAt(TikTokUi ui,String place){return videoLocation(ui,place).isPresent();}
    static Optional<Element> topTab(TikTokUi ui) {
        return ui.nodes().stream().filter(n->Set.of("Top","综合","热门").contains(TikTokUi.label(n))).findFirst();
    }
    static boolean searchResults(TikTokUi ui,String query) {
        return !ui.videoPage() && topTab(ui).isPresent()
                && ui.nodes().stream().anyMatch(n->query.equalsIgnoreCase(TikTokUi.label(n)));
    }
    static int searchTabsBottom(TikTokUi ui) {
        return ui.nodes().stream().filter(n->Set.of("Top","Videos","Users","Hashtags","Photos","Places","LIVE","Sounds","综合","视频","用户").contains(TikTokUi.label(n)))
                .mapToInt(n->bounds(n)[3]).max().orElse(0);
    }
    static List<Element> searchVideos(TikTokUi ui,int width,int height) {
        int header=searchTabsBottom(ui);
        Map<String,Element> unique=new LinkedHashMap<>();
        ui.nodes().stream().filter(n->id(n,"cover","video_cover","post_cover","search_video_cover","search_video","video_item","search_video_item")
                        || n.getAttribute("class").contains("ImageView"))
                .filter(n->{int[] b=bounds(n);return b[1]>=header && b[1]<height-100 && b[2]-b[0]>=width/4
                        && b[2]-b[0]<=width*3/4 && b[3]-b[1]>=height/12;})
                .sorted(Comparator.comparingInt((Element n)->bounds(n)[1]).thenComparingInt(n->bounds(n)[0]))
                .forEach(n->unique.putIfAbsent(Arrays.toString(bounds(n)),n));
        return new ArrayList<>(unique.values());
    }
    static Element clickableLocation(Element label) {
        Element candidate=label;
        while(candidate!=null) {
            int[] b=bounds(candidate);
            if("true".equals(candidate.getAttribute("clickable")) && b[2]>b[0] && b[3]>b[1])return candidate;
            candidate=candidate.getParentNode() instanceof Element parent?parent:null;
        }
        return label;
    }
    static Optional<Element> reviewEntry(TikTokUi ui) {
        return ui.nodes().stream().filter(n->id(n,"lfz","reviews_view_all","review_view_all","all_reviews"))
                .filter(n->TikTokUi.label(n).matches("(?i)(?:View all|查看全部|全部评价).*")).findFirst();
    }
    static boolean reviewListReady(TikTokUi ui) {
        return !ui.videoPage() && reviewEntry(ui).isEmpty() && !ui.has("Activities","Posts")
                && (!reviews(ui).isEmpty() || ui.has("No reviews yet","暂无评价"));
    }
    static boolean postsEnd(TikTokUi ui,String place) {
        if(!ui.videoPage() && named(ui,place) && (overview(ui,place) || ui.has("Posts","作品") || !posts(ui).isEmpty()))return true;
        return ui.nodes().stream().filter(n->!ui.videoPage() || id(n,"no_more_posts","end_message","empty_text"))
                .anyMatch(n->Set.of("No more posts","No more videos","没有更多作品","没有更多视频","已显示全部作品").contains(TikTokUi.label(n)));
    }
    static String postFingerprint(TikTokUi ui) {
        return String.join("|",ui.byId("title","user_name"),ui.byId("desc","video_desc","description"),ui.byId("cn1","comment_count"),ui.byId("op1","share_count"));
    }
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
