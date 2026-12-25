package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.module.domain.AddressVideo;
import com.phone.module.service.TikTokStorageService;
import org.w3c.dom.Element;
import java.nio.file.*;
import java.util.*;

/** Location routing shares TikTok's recorder/comments, while selecting only the POI Posts feed. */
class TikTokLocationCrawler {
    private final TikTokCrawler session;
    private final TikTokDevice device;
    private final String serial;
    private final Path output;
    TikTokLocationCrawler(TikTokCrawler session,TikTokDevice device,String serial,Path output){this.session=session;this.device=device;this.serial=serial;this.output=output;}

    TikTokCrawler.Result crawl(String target,String options,TikTokStorageService storage) throws Exception {
        String place=TikTokLocationIdentity.name(target),key=TikTokLocationIdentity.key(place);
        Map<String,Object> info=open(place);
        int configured=Integer.parseInt(AndroidCollector.setting("TIKTOK_LOCATION_MAX_POSTS","0"));
        int targetPosts=configured<=0?Integer.MAX_VALUE:configured;
        info.put("posts_target",configured<=0?0:configured);info.put("posts_until_end",configured<=0);
        session.runStep(info,"保存地点资料",()->storage.saveLocation(serial,place,info));
        if(options.contains("基本信息") || options.contains("评论")){
            session.runStep(info,"采集地点评价",()->collectReviews(place,info));
            session.runStep(info,"保存地点评价",()->storage.saveLocation(serial,place,info));
        }
        Map<String,AddressVideo> saved=new LinkedHashMap<>();
        for(AddressVideo row:session.readStep(info,"读取已有地点作品",()->storage.locationVideos(place),List.<AddressVideo>of()))saved.put(row.getUid(),row);
        List<Map<String,Object>> collected=new ArrayList<>();Set<String> seen=new HashSet<>();
        if(!enterPosts(place))return finish(place,options,storage,info,saved,seen,collected,true,"explicit_empty_posts");
        String lastId="",lastFingerprint="",endReason="not_confirmed";int stalled=0,recoveries=0;boolean ended=false;
        while(true) {
            TikTokUi ui=session.readStep(info,"读取地点作品页面",()->session.await(p->p.videoPage() || TikTokLocationUi.postsEnd(p,place),"地点作品加载",20000),new TikTokUi("<hierarchy/>"));
            if(TikTokLocationUi.postsEnd(ui,place)){ended=true;endReason="posts_feed_end";break;}
            if(!ui.videoPage()) {
                if(++recoveries>3){endReason="player_unavailable";break;}
                session.runStep(info,"恢复地点作品播放页",()->resumePosts(place,seen.size()));continue;
            }
            recoveries=0;
            TikTokCrawler.VideoIdentity identity=session.readStep(info,"读取地点作品 ID",session::currentVideo,
                    new TikTokCrawler.VideoIdentity(TikTokIdentity.localVideoId(),"","",ui.photoPost(),"作品 ID 读取失败"));
            session.runStep(info,"分享后恢复地点作品",()->session.await(TikTokUi::videoPage,"分享操作后返回地点作品",15000));
            String fingerprint=TikTokLocationUi.postFingerprint(ui);
            boolean samePost=identity.id().equals(lastId) || identity.id().startsWith("local-") && !fingerprint.replace("|","").isBlank() && fingerprint.equals(lastFingerprint);
            if(samePost) {
                if(++stalled>=3){endReason="navigation_stalled";break;}
                session.runStep(info,"重试切换下一条地点作品",this::next);continue;
            }
            if(!seen.add(identity.id())){ended=true;endReason="posts_feed_cycle";break;}
            stalled=0;lastId=identity.id();lastFingerprint=fingerprint;
            String uid=TikTokIdentity.videoKey(identity.id());AddressVideo old=saved.get(uid);
            if(old!=null && TikTokStorageService.complete(old,options)) {
                if(seen.size()>=targetPosts){endReason="configured_limit";break;}
                session.runStep(info,"切换已采集地点作品",this::next);continue;
            }
            Map<String,Object> video=session.metadata(ui);
            session.identityMetadata(video,identity);
            video.put("raw_id",identity.id());video.put("uid",uid);video.put("author",identity.author());video.put("share_url",identity.link());
            video.put("place_key",key);video.put("place_name",info.get("address"));video.put("place_region",info.get("region"));
            video.put("location_membership_source","location_posts_feed");video.put("video_location_matches",TikTokLocationUi.videoAt(ui,place));video.put("video_index",old==null?saved.size()+1:old.getVideoIndex());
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
            if(seen.size()>=targetPosts){endReason="configured_limit";break;}
            TikTokProgress.reportImportant("地点 "+info.get("address")+" 当前作品步骤已结束，正在进入下一条 Posts 作品");
            if(Boolean.TRUE.equals(video.get("requires_device_reset"))) {
                if("device_memory_pressure".equals(video.get("comments_end_reason"))){device.resetUi();session.shell("am","force-stop",DeviceProfiles.appPackage(serial));device.activate(DeviceProfiles.appPackage(serial));Thread.sleep(3000);}
                session.runStep(video,"恢复后定位下一条地点作品",()->resumePosts(place,seen.size()));
            }else session.runStep(video,"切换下一条地点作品",this::next);
        }
        return finish(place,options,storage,info,saved,seen,collected,ended,endReason);
    }

    private TikTokCrawler.Result finish(String place,String options,TikTokStorageService storage,Map<String,Object> info,
            Map<String,AddressVideo> saved,Set<String> seen,List<Map<String,Object>> collected,boolean ended,String reason) throws Exception {
        info.put("posts_complete",ended);info.put("posts_end_reason",reason);info.put("posts_seen_count",seen.size());
        if(ended){info.put("works_count",Integer.toString(seen.size()));info.put("works_count_source",reason);info.put("works_count_capped",false);}
        session.runStep(info,"保存地点最终结果",()->storage.saveLocation(serial,place,info));
        boolean dataComplete=seen.stream().allMatch(id->{AddressVideo row=saved.get(TikTokIdentity.videoKey(id));return row!=null && TikTokStorageService.complete(row,options);});
        boolean reviewsComplete=!(options.contains("基本信息") || options.contains("评论")) || Boolean.TRUE.equals(info.get("reviews_complete"));
        return new TikTokCrawler.Result(collected,ended && dataComplete && reviewsComplete,
                "地点 Posts 已处理 "+seen.size()+" 条，结束原因="+reason+"；Reviews 与每条视频结果分别保留完整性状态");
    }

    private void resumePosts(String place,int processed) throws Exception {
        open(place);if(!enterPosts(place))return;
        for(int index=0;index<processed;index++)next();
    }

    Map<String,Object> open(String place) throws Exception {
        Map<String,Object> entry=new LinkedHashMap<>();
        TikTokUi ui=session.page();
        if(TikTokLocationUi.named(ui,place) && !ui.byId("ly2").isBlank()){session.back();ui=session.page();}
        if(TikTokLocationUi.named(ui,place)) {
            for(int i=0;i<15 && !TikTokLocationUi.overview(ui,place);i++){swipe(false);ui=session.page();}
        }
        if(!TikTokLocationUi.overview(ui,place)) {
            boolean reused=false;
            try {reused=enterVideoLocation(ui,place,entry);}
            catch(Exception error) {
                if(TikTokCollectionRecovery.mustStop(error))throw error;
                TikTokCollectionRecovery.record(entry,"核验当前视频地址入口",error);
            }
            if(reused)entry.put("location_entry_source","current_video_location");
            else {openFromTop(place,entry);entry.put("location_entry_source","top_video_location");}
        } else {
            entry.put("location_entry_source","existing_location_detail");
        }
        ui=session.await(p->TikTokLocationUi.overview(p,place),"地点信息加载",20000);
        Thread.sleep(Math.max(0,Integer.parseInt(AndroidCollector.setting("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS","5000"))));
        ui=session.await(p->TikTokLocationUi.overview(p,place),"核对地点截图身份",10000);
        Map<String,Object> info=TikTokLocationUi.profile(ui,place);
        info.putAll(entry);info.put("search_query",TikTokLocationIdentity.query(place));
        info.put("address_image",session.screenshot(TikTokPaths.area(output,"images").resolve("location_"+UUID.randomUUID()+".png")));
        return info;
    }

    private boolean enterVideoLocation(TikTokUi ui,String place,Map<String,Object> entry) throws Exception {
        Optional<Element> badge=TikTokLocationUi.videoLocation(ui,place);
        if(badge.isEmpty())return false;
        Element target=TikTokLocationUi.clickableLocation(badge.get());int[] bounds=TikTokLocationUi.bounds(target);
        if(bounds[2]<=bounds[0] || bounds[3]<=bounds[1])return false;
        entry.put("matched_video_location",TikTokUi.label(badge.get()));
        TikTokProgress.reportImportant("视频地址标签与目标一致："+TikTokUi.label(badge.get())+"，进入地址详情");
        session.tap(target);
        TikTokUi detail=session.await(p->TikTokLocationUi.overview(p,place)
                || !p.videoPage() && !p.byId("lue","place_address").isBlank(),"视频地址详情",12000);
        if(!TikTokLocationUi.overview(detail,place)) {
            TikTokProgress.reportImportant("视频地址入口未返回匹配且有资料的详情页，继续核验 Top 其他视频");
            return false;
        }
        return true;
    }

    private void selectTop(String query) throws Exception {
        TikTokUi ui=session.await(p->TikTokLocationUi.topTab(p).isPresent(),"搜索 Top 分类",15000);
        session.tap(TikTokLocationUi.topTab(ui).orElseThrow());Thread.sleep(700);
        session.await(p->TikTokLocationUi.searchResults(p,query),"Top 搜索结果",15000);
    }

    private void returnToTop(String query) throws Exception {
        for(int attempt=0;attempt<4;attempt++) {
            try {
                if(TikTokLocationUi.searchResults(session.page(),query))return;
                session.back();
            } catch(Exception error) {
                if(TikTokCollectionRecovery.mustStop(error))throw error;
                TikTokProgress.reportImportant("返回 Top 结果失败，重新执行当前地址搜索："+error.getMessage());
                break;
            }
        }
        if(!TikTokLocationUi.searchResults(session.page(),query)) {
            session.beginSearch(query);selectTop(query);
        }
    }

    private void openFromTop(String place,Map<String,Object> entry) throws Exception {
        String query=TikTokLocationIdentity.query(place);
        if(!TikTokLocationUi.searchResults(session.page(),query))session.beginSearch(query);
        selectTop(query);
        TikTokProgress.reportImportant("地址搜索使用 Top 视频结果："+query);
        int inspected=0;
        for(int viewport=0;viewport<8;viewport++) {
            TikTokUi results=session.page();
            List<int[]> points=new ArrayList<>();
            for(Element card:TikTokLocationUi.searchVideos(results,device.width(),device.height())) {
                int[] b=TikTokLocationUi.bounds(card);
                points.add(new int[]{(b[0]+b[2])/2,(b[1]+Math.min(b[3],device.height()-100))/2});
            }
            if(points.isEmpty()) {
                // Some Top thumbnails are rendered without accessibility children. Only probe the two
                // visible columns after confirming the exact search query and the Top category.
                if(!TikTokLocationUi.searchResults(results,query))break;
                int header=Math.max(TikTokLocationUi.searchTabsBottom(results),device.height()/10);
                int y=Math.min(device.height()-150,header+Math.min(device.width()/2,(device.height()-header)/3));
                points.add(new int[]{device.width()/4,y});points.add(new int[]{device.width()*3/4,y});
            }
            for(int[] point:points) {
                inspected++;boolean entered=false,recover=true;
                try {
                    TikTokProgress.reportImportant("核验 Top 第 "+inspected+" 个视频的地址标签");
                    session.shell("input","tap",Integer.toString(point[0]),Integer.toString(point[1]));Thread.sleep(650);
                    TikTokUi video=session.await(TikTokUi::videoPage,"Top 视频打开",12000);
                    for(int wait=0;video.videoPage() && TikTokLocationUi.videoLocation(video,place).isEmpty() && wait<3;wait++) {
                        Thread.sleep(350);video=session.page();
                    }
                    entered=enterVideoLocation(video,place,entry);
                    if(entered){entry.put("top_candidates_checked",inspected);return;}
                } catch(Exception error) {
                    if(TikTokCollectionRecovery.mustStop(error)){recover=false;throw error;}
                    TikTokCollectionRecovery.record(entry,"Top 候选 "+inspected,error);
                } finally {
                    if(!entered && recover)returnToTop(query);
                }
            }
            swipe(true);
        }
        throw new IllegalStateException("Top 视频中尚未找到地址标签一致且详情有资料的地点："+query+"，已核验 "+inspected+" 个候选");
    }

    boolean openReviewList(String place) throws Exception {
        for(int attempt=0;attempt<12;attempt++) {
            TikTokUi ui=session.page();
            Optional<Element> viewAll=TikTokLocationUi.reviewEntry(ui);
            if(viewAll.isPresent()) {
                TikTokProgress.reportImportant("点击 Reviews 区域的 View all，读取地点评价");
                session.tap(TikTokLocationUi.clickableLocation(viewAll.get()));Thread.sleep(500);return true;
            }
            if(ui.has("Posts","作品") && !TikTokLocationUi.posts(ui).isEmpty())swipe(false);else swipe(true);
        }
        // The review count in the location header is another entry into the same Reviews list.
        // Never use the generic View all button belonging to Activities or photos.
        for(int attempt=0;attempt<15;attempt++) {
            TikTokUi ui=session.page();
            Optional<Element> count=ui.nodes().stream().filter(n->TikTokLocationUi.id(n,"lxl","reviews_count")).findFirst();
            if(count.isPresent()){session.tap(TikTokLocationUi.clickableLocation(count.get()));Thread.sleep(500);return true;}
            swipe(false);
        }
        return false;
    }

    void collectReviews(String place,Map<String,Object> info) throws Exception {
        int configured=Integer.parseInt(AndroidCollector.setting("TIKTOK_LOCATION_REVIEW_LIMIT","0"));int limit=configured<=0?Integer.MAX_VALUE:configured;
        long expected=Long.parseLong(info.get("comments_count").toString());
        Map<String,Map<String,Object>> rows=new LinkedHashMap<>();Set<String> expanded=new HashSet<>();
        boolean finished=expected==0,complete=finished,entered=false,fatal=false;String reason=finished?"zero_reviews":"stalled";
        try {
            if(!finished) {
                entered=openReviewList(place);
                if(!entered)throw new IllegalStateException("未找到 Reviews 的全部评价入口，继续获取 Posts");
                session.await(p->{
                    if(p.has("No internet connection","Network error","无网络连接","网络错误"))throw new IllegalStateException("Reviews 全部评价页面无法加载，返回地址页继续 Posts");
                    return TikTokLocationUi.reviewListReady(p);
                },"Reviews 全部评价加载",10000);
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
            fatal=TikTokCollectionRecovery.mustStop(error);if(fatal)throw error;
            info.put("reviews_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));reason="error";
        } finally {
            info.put("comments",new ArrayList<>(rows.values()));info.put("reviews_complete",complete);info.put("reviews_collection_finished",true);info.put("reviews_end_reason",reason);
            final boolean all=complete;final String end=reason;
            session.runStep(info,"保存地点评价文件",()->{
                Path json=TikTokPaths.area(output,"videosDir").resolve("place_reviews_"+UUID.nameUUIDFromBytes(TikTokLocationIdentity.key(place).getBytes(java.nio.charset.StandardCharsets.UTF_8))+".json");
                Files.writeString(json,JSON.toJSONString(Map.of("comments",rows.values(),"totalComments",expected,"complete",all,"end_reason",end),true));
                info.put("json_path",DouyinPathUtils.webPath(json.toString()));
            });
            if(entered && !fatal)session.runStep(info,"从 Reviews 返回地址页继续 Posts",()->{
                session.back();
                if(!TikTokLocationUi.named(session.page(),place))open(place);
            });
        }
    }

    boolean enterPosts(String place) throws Exception {
        for(int attempt=0;attempt<35;attempt++) {
            TikTokUi ui=session.page();if(!TikTokLocationUi.named(ui,place))throw new IllegalStateException("已离开目标地点，未进入 Posts");
            if(ui.has("No posts yet","暂无作品") && ui.has("Posts","作品"))return false;
            if(!TikTokLocationUi.posts(ui).isEmpty()) {
                Element first=TikTokLocationUi.posts(ui).get(0);session.tap(first);
                session.await(TikTokUi::videoPage,"地点 Posts 首条作品",20000);return true;
            }
            swipe(true);
        }
        throw new IllegalStateException("未在目标地点找到 Posts 作品区域");
    }
    void swipe(boolean forward) throws Exception {
        session.shell("input","swipe",""+(device.width()/2),""+(device.height()*(forward?85:30)/100),""+(device.width()/2),""+(device.height()*(forward?32:85)/100),"650");Thread.sleep(450);
    }
    void next() throws Exception{session.shell("input","swipe",""+(device.width()/2),""+(device.height()*8/10),""+(device.width()/2),""+(device.height()/4),"650");Thread.sleep(700);}
}
