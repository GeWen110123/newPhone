package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.module.domain.AddressVideo;
import com.phone.module.service.TikTokStorageService;
import org.w3c.dom.Element;
import java.nio.file.*;
import java.util.*;

/** Location routing shares TikTok's recorder/comments, while selecting only the POI Posts feed. */
final class TikTokLocationCrawler {
    private final TikTokCrawler session;
    private final TikTokDevice device;
    private final String serial;
    private final Path output;
    TikTokLocationCrawler(TikTokCrawler session,TikTokDevice device,String serial,Path output){this.session=session;this.device=device;this.serial=serial;this.output=output;}

    TikTokCrawler.Result crawl(String target,String options,TikTokStorageService storage) throws Exception {
        String place=TikTokLocationIdentity.name(target),key=TikTokLocationIdentity.key(place);
        Map<String,Object> info=open(place);
        int configured=Integer.parseInt(AndroidCollector.setting("TIKTOK_LOCATION_MAX_POSTS","101"));
        int targetPosts=configured<=0?101:Math.min(101,configured);
        info.put("posts_target",targetPosts);
        session.runStep(info,"保存地点资料",()->storage.saveLocation(serial,place,info));
        if(options.contains("基本信息") || options.contains("评论")){
            session.runStep(info,"采集地点评价",()->collectReviews(place,info));
            session.runStep(info,"保存地点评价",()->storage.saveLocation(serial,place,info));
        }
        Map<String,AddressVideo> saved=new LinkedHashMap<>();for(AddressVideo row:storage.locationVideos(place))saved.put(row.getUid(),row);
        if(complete(saved.values(),options)>=targetPosts){if(targetPosts==101){info.put("works_count","101");info.put("works_count_capped",true);info.put("works_count_source","collected_limit");storage.saveLocation(serial,place,info);}return new TikTokCrawler.Result(List.of(),true,"地点 Posts 已达到本次采集目标");}
        List<Map<String,Object>> collected=new ArrayList<>();Set<String> seen=new HashSet<>();
        if(!enterPosts(place)){info.put("works_count","0");info.put("works_count_source","explicit_empty_posts");storage.saveLocation(serial,place,info);return new TikTokCrawler.Result(List.of(),true,"地点 Posts 没有公开作品，任务已完成");}
        for(int scanned=0;scanned<Math.max(40,saved.size()+targetPosts*4);scanned++) {
            TikTokUi ui=session.await(p->p.videoPage() || TikTokLocationUi.named(p,place),"地点作品加载",20000);
            if(!TikTokLocationUi.videoAt(ui,place))break;
            TikTokCrawler.VideoIdentity identity=session.readStep(info,"读取地点作品 ID",session::currentVideo,
                    new TikTokCrawler.VideoIdentity(TikTokIdentity.localVideoId(),"","",ui.photoPost(),"作品 ID 读取失败"));
            session.runStep(info,"分享后恢复地点作品",()->session.await(p->TikTokLocationUi.videoAt(p,place),"分享操作后核对地点作品",15000));
            if(!seen.add(identity.id()))break;
            String uid=TikTokIdentity.videoKey(identity.id());AddressVideo old=saved.get(uid);
            if(old!=null && TikTokStorageService.complete(old,options)){next();continue;}
            Map<String,Object> video=session.metadata(session.page());
            session.identityMetadata(video,identity);
            video.put("raw_id",identity.id());video.put("uid",uid);video.put("author",identity.author());video.put("share_url",identity.link());
            video.put("place_key",key);video.put("place_name",info.get("address"));video.put("place_region",info.get("region"));
            video.put("location_membership_source","posts_feed_and_video_place_badge");video.put("video_index",old==null?saved.size()+1:old.getVideoIndex());
            video.put("timestamp",java.time.Instant.now().toString());if(identity.photo())video.put("media_type","photo");
            session.runStep(video,"保存地点作品截图",()->video.put("screenshot_path",session.screenshot(TikTokPaths.screenshot(output,((Number)video.get("video_index")).intValue(),System.currentTimeMillis()))));
            if(options.contains("基本信息") || identity.author().isBlank()) {
                session.runStep(video,"读取地点作品发布者",()->{
                    Map<String,Object> publisher=session.publisher(identity.author());
                    String actual=Objects.toString(publisher.get("id"),"");
                    video.put("author",actual);video.put("publisher_info",publisher);
                    session.runStep(video,"保存作品发布者资料",()->storage.saveAccount(serial,actual,publisher));
                });
            }
            if(options.contains("视频") && (old==null || !TikTokStorageService.complete(old,"视频")))session.runStep(video,"录制地点作品",()->session.record(video,identity.id()));
            if(options.contains("评论") && (old==null || !TikTokStorageService.complete(old,"评论"))) {
                if(Boolean.TRUE.equals(video.get("recording_complete")))session.runStep(video,"保存地点录屏进度",()->storage.saveLocationVideo(serial,place,video));
                if(!session.runStep(video,"采集地点作品评论",()->session.collectComments(video,identity.id(),storage,Objects.toString(video.get("author"),"")))) {
                    video.put("comment_collection_finished",true);video.put("comments_complete",false);
                }
            }
            video.put("collection_finished",true);
            session.runStep(video,"保存地点作品",()->storage.saveLocationVideo(serial,place,video));
            session.runStep(video,"保存地点作品本地结果",()->session.captureSnapshot(video));collected.add(video);
            var current=session.readStep(video,"读取地点保存结果",()->storage.locationVideos(place),new ArrayList<>(saved.values()));
            saved.clear();for(AddressVideo row:current)saved.put(row.getUid(),row);
            session.runStep(info,"保存地点采集进度",()->storage.saveLocation(serial,place,info));
            if(complete(saved.values(),options)>=targetPosts) {
                if(targetPosts==101){info.put("works_count","101");info.put("works_count_capped",true);info.put("works_count_source","collected_limit");storage.saveLocation(serial,place,info);}
                return new TikTokCrawler.Result(collected,true,"地点 Posts 已达到本次目标 "+targetPosts+" 条，评论按每条本次实际结果保存");
            }
            if(collected.size()>=targetPosts)break;
            TikTokProgress.reportImportant("地点 "+info.get("address")+" 当前作品已保存，正在进入下一条 Posts 作品");
            if(Boolean.TRUE.equals(video.get("requires_device_reset"))) {
                if("device_memory_pressure".equals(video.get("comments_end_reason"))){device.resetUi();session.shell("am","force-stop",DeviceProfiles.appPackage(serial));device.activate(DeviceProfiles.appPackage(serial));Thread.sleep(3000);}
                open(place);if(!enterPosts(place))break;seen.clear();
            }else session.runStep(video,"切换下一条地点作品",this::next);
        }
        return new TikTokCrawler.Result(collected,false,"地点 Posts 本轮结果已保存，尚未核验达到目标或列表末尾");
    }

    private static long complete(Collection<AddressVideo> rows,String options){return rows.stream().filter(row->TikTokStorageService.complete(row,options)).map(AddressVideo::getUid).distinct().count();}

    Map<String,Object> open(String place) throws Exception {
        TikTokUi ui=session.page();
        if(TikTokLocationUi.named(ui,place) && !ui.byId("ly2").isBlank()){session.back();ui=session.page();}
        if(TikTokLocationUi.named(ui,place)) {
            for(int i=0;i<15 && !TikTokLocationUi.overview(ui,place);i++){swipe(false);ui=session.page();}
        }
        if(!TikTokLocationUi.overview(ui,place)) {
            session.beginSearch(TikTokLocationIdentity.query(place));boolean entered=false;int renderedCandidate=0;
            for(int attempt=0;attempt<15;attempt++) {
                ui=session.page();if(TikTokLocationUi.overview(ui,place)){entered=true;break;}
                Optional<Element> tab=ui.nodes().stream().filter(n->Set.of("Places","地点","位置").contains(TikTokUi.label(n))).findFirst();
                boolean selected=ui.nodes().stream().anyMatch(n->Set.of("Places","地点","位置").contains(TikTokUi.label(n)) && "true".equals(n.getAttribute("selected")));
                if(tab.isPresent() && !selected){session.tap(tab.get());Thread.sleep(600);continue;}
                Optional<Element> candidate=ui.nodes().stream().filter(n->TikTokLocationIdentity.matches(TikTokUi.label(n),place) && !n.getAttribute("class").contains("EditText"))
                        .filter(n->TikTokLocationUi.bounds(n)[1]>150).findFirst();
                if(candidate.isPresent()){session.tap(candidate.get());Thread.sleep(700);continue;}
                if(selected && renderedCandidate<5) {
                    // Some Places cards render their text but expose no accessibility children.
                    // Probe a bounded result row, then accept it only after the detail title matches.
                    if(renderedCandidate==0)Thread.sleep(2000);
                    int bottom=ui.nodes().stream().filter(n->Set.of("Places","地点","位置").contains(TikTokUi.label(n))).mapToInt(n->TikTokLocationUi.bounds(n)[3]).max().orElseThrow();
                    int y=bottom+(int)((renderedCandidate+++.5)*Math.max(80,device.width()/8));
                    if(y>=device.height()*9/10)break;
                    System.out.println("[tiktok-place-candidate] row="+renderedCandidate+" x="+(device.width()/3)+" y="+y);
                    session.shell("input","tap",""+(device.width()/3),""+y);Thread.sleep(700);
                    TikTokUi opened=session.await(p->TikTokLocationUi.overview(p,place) || !p.byId("lue").isBlank() || !p.byId("esy").isBlank(),"核验 Places 候选地点",20000);
                    if(TikTokLocationUi.overview(opened,place)){entered=true;ui=opened;break;}
                    if(!opened.byId("lue").isBlank()){session.back();session.await(p->!p.byId("esy").isBlank(),"返回 Places 搜索结果",15000);}
                    continue;
                }
                swipe(true);
            }
            if(!entered)ui=session.await(p->TikTokLocationUi.overview(p,place),"目标地点详情",20000);
        }
        ui=session.await(p->TikTokLocationUi.overview(p,place),"地点信息加载",20000);
        Thread.sleep(Math.max(0,Integer.parseInt(AndroidCollector.setting("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS","5000"))));
        ui=session.await(p->TikTokLocationUi.overview(p,place),"核对地点截图身份",10000);
        Map<String,Object> info=TikTokLocationUi.profile(ui,place);
        info.put("address_image",session.screenshot(TikTokPaths.area(output,"images").resolve("location_"+UUID.randomUUID()+".png")));
        return info;
    }

    private void collectReviews(String place,Map<String,Object> info) throws Exception {
        int configured=Integer.parseInt(AndroidCollector.setting("TIKTOK_LOCATION_REVIEW_LIMIT","2000"));int limit=configured<=0?2000:Math.min(2000,configured);
        long expected=Long.parseLong(info.get("comments_count").toString());
        Map<String,Map<String,Object>> rows=new LinkedHashMap<>();Set<String> expanded=new HashSet<>();
        boolean finished=expected==0,complete=finished;String reason=finished?"zero_reviews":"stalled";
        try {
            if(!finished) {
                session.click(n->TikTokLocationUi.id(n,"lxl","reviews_count"),"地点 Reviews");
                session.await(p->!TikTokLocationUi.reviews(p).isEmpty() || p.has("No reviews yet","暂无评价"),"地点评价加载",30000);
                int stalls=0;
                while((rows.size()<limit || rows.values().stream().anyMatch(row->!Boolean.TRUE.equals(row.get("content_complete")))) && stalls<5) {
                    TikTokUi ui=session.page();
                    Set<String> pending=new HashSet<>();
                    for(Map<String,Object> row:TikTokLocationUi.reviews(ui))if(rows.containsKey(TikTokLocationUi.reviewKey(row)))pending.add(row.get("content").toString());
                    Optional<Element> more=ui.nodes().stream().filter(n->TikTokLocationUi.id(n,"text","review_text") && TikTokLocationUi.shortened(TikTokUi.label(n)))
                            .filter(n->rows.size()<limit || pending.contains(TikTokUi.label(n)))
                            .filter(n->TikTokLocationUi.bounds(n)[3]<device.height()-100 && expanded.add(TikTokUi.label(n))).findFirst();
                    if(more.isPresent()){session.tap(more.get());Thread.sleep(300);continue;}
                    int before=rows.size();
                    for(Map<String,Object> row:TikTokLocationUi.reviews(ui)) {
                        String key=TikTokLocationUi.reviewKey(row);Map<String,Object> previous=rows.get(key);
                        if((rows.size()<limit || previous!=null) && (previous==null || row.get("content").toString().length()>=previous.get("content").toString().length()))rows.put(key,row);
                    }
                    boolean fullText=rows.values().stream().allMatch(row->Boolean.TRUE.equals(row.get("content_complete")));
                    if(expected>=0 && rows.size()>=expected && fullText){complete=true;reason="review_count";break;}
                    if(ui.has("No more reviews","没有更多评价","No reviews yet","暂无评价")){complete=true;reason="visible_end";break;}
                    if(rows.size()>=limit && fullText){reason="review_limit";break;}
                    stalls=rows.size()==before?stalls+1:0;swipe(true);
                }
            }
        } catch(Exception error) {
            if(TikTokCollectionRecovery.mustStop(error))throw error;
            info.put("reviews_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));reason="error";
        } finally {
            info.put("comments",new ArrayList<>(rows.values()));info.put("reviews_complete",complete);info.put("reviews_collection_finished",true);info.put("reviews_end_reason",reason);
            Path json=TikTokPaths.area(output,"videosDir").resolve("place_reviews_"+UUID.nameUUIDFromBytes(TikTokLocationIdentity.key(place).getBytes(java.nio.charset.StandardCharsets.UTF_8))+".json");
            Files.writeString(json,JSON.toJSONString(Map.of("comments",rows.values(),"totalComments",expected,"complete",complete,"end_reason",reason),true));
            info.put("json_path",DouyinPathUtils.webPath(json.toString()));
            if(!finished){session.back();session.await(p->TikTokLocationUi.overview(p,place),"返回地点详情",20000);}
        }
    }

    private boolean enterPosts(String place) throws Exception {
        for(int attempt=0;attempt<35;attempt++) {
            TikTokUi ui=session.page();if(!TikTokLocationUi.named(ui,place))throw new IllegalStateException("已离开目标地点，未进入 Posts");
            if(ui.has("No posts yet","暂无作品") && ui.has("Posts","作品"))return false;
            if(ui.has("Posts","作品") && !TikTokLocationUi.posts(ui).isEmpty()) {
                Element first=TikTokLocationUi.posts(ui).get(0);session.tap(first);
                session.await(p->TikTokLocationUi.videoAt(p,place),"地点 Posts 首条作品",20000);return true;
            }
            swipe(true);
        }
        throw new IllegalStateException("未在目标地点找到 Posts 作品区域");
    }
    private void swipe(boolean forward) throws Exception {
        session.shell("input","swipe",""+(device.width()/2),""+(device.height()*(forward?85:30)/100),""+(device.width()/2),""+(device.height()*(forward?32:85)/100),"650");Thread.sleep(450);
    }
    private void next() throws Exception{session.shell("input","swipe",""+(device.width()/2),""+(device.height()*8/10),""+(device.width()/2),""+(device.height()/4),"650");Thread.sleep(700);}
}
