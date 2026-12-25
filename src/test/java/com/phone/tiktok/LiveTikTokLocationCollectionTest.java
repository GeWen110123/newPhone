package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.common.config.RuoYiConfig;
import com.phone.framework.config.RedisConfig;
import com.phone.module.domain.Video;
import com.phone.module.service.DeviceLeaseService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.*;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real device + recording + production mappers; the business data is isolated in a local H2 database. */
@EnabledIfEnvironmentVariable(named="TIKTOK_LOCATION_COLLECTION_LIVE_TEST",matches="true")
class LiveTikTokLocationCollectionTest {
    @Test void runsTheEntireLocationCollectionAndAuditsEverySavedVideo() throws Exception {
        String serial=DeviceProfiles.tiktokSerial(),place=AndroidCollector.setting("TIKTOK_LOCATION_LIVE_QUERY","SENSO-JI");
        Path output=Path.of("target/tiktok-location-collection-live",Long.toString(System.currentTimeMillis())).toAbsolutePath();
        Files.createDirectories(output.resolve("audit"));System.out.println("COLLECTION_LIVE_OUTPUT="+output);
        String resume=AndroidCollector.setting("TIKTOK_LOCATION_COLLECTION_RESUME_FROM","");
        if(!resume.isBlank()) {
            Path seed=Path.of(resume).toAbsolutePath().normalize();
            assertTrue(seed.startsWith(Path.of("target/tiktok-location-collection-live").toAbsolutePath().normalize()),"仅允许复制本项目的独立验收库");
            Files.copy(seed.resolve("collection.mv.db"),output.resolve("collection.mv.db"));
            try(var files=Files.walk(seed.resolve("tiktok"))) {
                for(Path file:files.toList()) {
                    Path destination=output.resolve("tiktok").resolve(seed.resolve("tiktok").relativize(file));
                    if(Files.isDirectory(file))Files.createDirectories(destination);else Files.copy(file,destination);
                }
            }
            Files.writeString(output.resolve("resumed-from.txt"),seed.toString());
        }
        var yaml=new YamlPropertiesFactoryBean();yaml.setResources(new ClassPathResource("application.yml"));
        var environment=new StandardEnvironment();environment.getPropertySources().addLast(new PropertiesPropertySource("project",yaml.getObject()));
        var config=new RedisStandaloneConfiguration(environment.getRequiredProperty("spring.redis.host"),environment.getProperty("spring.redis.port",Integer.class,6379));
        config.setDatabase(environment.getProperty("spring.redis.database",Integer.class,0));
        String password=environment.getProperty("spring.redis.password");if(password!=null && !password.isBlank())config.setPassword(password);
        var factory=new LettuceConnectionFactory(config,LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(5)).build());factory.afterPropertiesSet();
        var leases=new DeviceLeaseService(new RedisConfig().redisTemplate(factory));
        String key=DeviceLeaseService.key(serial),token=null;
        Object previous=ReflectionTestUtils.getField(RuoYiConfig.class,"profile");
        try {
            token=leases.acquire(key);assertNotNull(token,"设备被其他任务占用，未操作模拟器");
            new RuoYiConfig().setProfile(output.toString());
            try(var renewal=leases.keepAlive(key,token);var local=new TikTokLocalStore(output.resolve("collection"));
                var device=new TikTokDevice.Adb(serial);var crawler=new TikTokCrawler(device,serial,output.resolve("tiktok"))) {
                var audit=new Audit(local,output,place);
                for(String uid:AndroidCollector.setting("TIKTOK_LOCATION_COLLECTION_RETRY_UIDS","").split(","))if(!uid.isBlank()) {
                    assertTrue(uid.matches("tiktok:(?:[0-9]{10,30}|local-[0-9a-f]{32})"));
                    local.jdbc.update("delete from comment where uid=?",uid);
                    local.jdbc.update("delete from address_video where uid=?",uid);
                }
                try(var progress=TikTokProgress.listen(update->{
                    try {
                        Files.writeString(output.resolve("progress.log"),Instant.now()+" "+update.detail()+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                        System.out.println("LIVE_PROGRESS="+update.detail());
                        if(update.detail().contains("当前作品步骤已结束")) {
                            audit.latest();
                            if(audit.checks.values().stream().anyMatch(check->!Boolean.TRUE.equals(check.get("passed"))))Thread.currentThread().interrupt();
                        }
                        audit.status(update.detail());
                        if(Files.exists(output.resolve("cancel.flag")))Thread.currentThread().interrupt();
                    } catch(Exception error) {
                        try {Files.writeString(output.resolve("audit-errors.log"),error+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);}
                        catch(Exception ignored) { }
                    }
                })) {
                    try {
                        Files.writeString(output.resolve("initial.xml"),device.source());Files.write(output.resolve("initial.png"),device.screenshot());
                        String focused=AndroidCollector.setting("TIKTOK_LOCATION_COLLECTION_SINGLE_VIDEO","");
                        if(!focused.isBlank()) {
                            assertTrue(focused.matches("[0-9]{10,30}"));
                            device.shell("am","start","-W","-a","android.intent.action.VIEW","-d","snssdk1233://aweme/detail/"+focused,"-p",DeviceProfiles.appPackage(serial));
                            Thread.sleep(2000);crawler.await(TikTokUi::videoPage,"指定作品播放器",30000);
                            var identity=crawler.currentVideo();assertEquals(focused,identity.id(),"深链未打开指定作品，禁止采集其他内容作为复测结果");
                            Files.writeString(output.resolve("focused-identity.json"),JSON.toJSONString(Map.of("id",identity.id(),"author",identity.author(),"link",identity.link()),true));
                            if(Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_COMMENT_DIAGNOSTIC_ONLY","false"))) {
                                crawler.click(n->n.getAttribute("resource-id").endsWith(":id/cqm") || n.getAttribute("content-desc").contains("Read or add comments"),"诊断指定作品评论入口");
                                crawler.await(p->!TikTokCrawler.parseComments(p).isEmpty(),"诊断评论内容",30000);
                                Files.writeString(output.resolve("comments.xml"),device.source());Files.write(output.resolve("comments.png"),device.screenshot());
                                Files.writeString(output.resolve("parsed-comments.json"),JSON.toJSONString(TikTokCrawler.parseComments(crawler.page()),true));return;
                            }
                            var video=crawler.metadata(crawler.page());crawler.identityMetadata(video,identity);
                            video.put("raw_id",identity.id());video.put("uid",TikTokIdentity.videoKey(identity.id()));video.put("author",identity.author());
                            video.put("share_url",identity.link());video.put("place_key",TikTokLocationIdentity.key(place));video.put("video_index",1);
                            var publisher=crawler.publisher("");video.put("author",publisher.get("id"));video.put("publisher_info",publisher);
                            local.storage.saveAccount(serial,publisher.get("id").toString(),publisher);
                            crawler.record(video,focused);crawler.collectComments(video,focused,local.storage,publisher.get("id").toString());
                            video.put("collection_finished",true);local.storage.saveLocationVideo(serial,place,video);crawler.captureSnapshot(video);
                            audit.all();Files.writeString(output.resolve("focused-verification.json"),JSON.toJSONString(audit.checks.values(),true));
                            Files.writeString(output.resolve("final.xml"),device.source());Files.write(output.resolve("final.png"),device.screenshot());
                            assertEquals(1,audit.checks.size());assertTrue(audit.checks.values().stream().allMatch(check->Boolean.TRUE.equals(check.get("passed"))),"指定作品保存核验未通过");
                            audit.status("指定作品逐条保存核验通过");return;
                        }
                        var result=crawler.location(place,"地址,基本信息,视频,评论",local.storage);
                        var location=audit.location();audit.all();
                        var report=new LinkedHashMap<String,Object>();
                        report.put("endedAt",Instant.now().toString());report.put("location",location);
                        report.put("resultMessage",result.message());report.put("dataComplete",result.complete());report.put("videos",audit.checks.values());
                        report.put("reviewsFailureObserved",!location.getBooleanValue("reviews_complete") && location.containsKey("reviews_error"));
                        report.put("postsContinued",!audit.checks.isEmpty());
                        Files.writeString(output.resolve("verification.json"),JSON.toJSONString(report,true));
                        Files.writeString(output.resolve("final.xml"),device.source());Files.write(output.resolve("final.png"),device.screenshot());
                        assertFalse(audit.checks.isEmpty(),"没有保存任何真实 Posts 视频");
                        assertTrue(location.getBooleanValue("posts_complete"),"尚未确认 Posts 列表结束："+location.getString("posts_end_reason"));
                        assertTrue(audit.checks.values().stream().allMatch(check->Boolean.TRUE.equals(check.get("passed"))),"部分视频未通过录屏、评论或人员资料保存核验，见 verification.json");
                        audit.status("完整流程及逐条保存核验通过");
                    } catch(Throwable error) {
                        boolean interrupted=Thread.interrupted();
                        audit.all();audit.status("验收未通过："+error);
                        Files.writeString(output.resolve("failure.txt"),error.toString());
                        Files.writeString(output.resolve("partial-audit.json"),JSON.toJSONString(audit.checks.values(),true));
                        try {Files.writeString(output.resolve("failure.xml"),device.source());Files.write(output.resolve("failure.png"),device.screenshot());}
                        catch(Exception diagnostic){error.addSuppressed(diagnostic);}
                        if(interrupted)Thread.currentThread().interrupt();
                        throw error;
                    }
                }
            }
        } finally {
            ReflectionTestUtils.setField(RuoYiConfig.class,"profile",previous);
            if(token!=null)leases.release(key,token);factory.destroy();
        }
    }

    private static final class Audit {
        final TikTokLocalStore local;
        final Path root;
        final String place;
        final Map<String,Map<String,Object>> checks=new LinkedHashMap<>();
        final Map<String,String> versions=new HashMap<>();
        Audit(TikTokLocalStore local,Path root,String place){this.local=local;this.root=root;this.place=place;}

        JSONObject location() {
            var rows=local.jdbc.queryForList("select json_string from account where douyin_id=?",TikTokLocationIdentity.key(place));
            return rows.isEmpty()?new JSONObject():JSON.parseObject(Objects.toString(rows.get(0).get("json_string"),"{}"));
        }

        void latest() throws Exception {
            for(var row:local.jdbc.queryForList("select * from address_video where address=? order by video_index desc limit 1",TikTokLocationIdentity.key(place)))check(row);
        }
        void all() throws Exception {
            for(var row:local.jdbc.queryForList("select * from address_video where address=? order by video_index",TikTokLocationIdentity.key(place)))check(row);
        }
        void check(Map<String,Object> row) throws Exception {
            String uid=row.get("uid").toString(),raw=Objects.toString(row.get("json_string"),"{}");
            if(raw.equals(versions.get(uid)))return;
            JSONObject data=JSON.parseObject(raw);Map<String,Object> check=new LinkedHashMap<>();
            check.put("uid",uid);check.put("videoIndex",row.get("video_index"));check.put("publisher",row.get("douyin_id"));
            Video adapter=new Video();adapter.setUid(uid);adapter.setVideoPath((String)row.get("video_path"));adapter.setJsonString(raw);
            boolean recording=TikTokRecordingIntegrity.complete(adapter);
            check.put("recordingVerified",recording);check.put("videoPath",row.get("video_path"));
            check.put("recordingTargetSeconds",data.get("recording_target_seconds"));check.put("recordingActualSeconds",data.get("recording_actual_seconds"));
            var publishers=local.jdbc.queryForList("select json_string from account where douyin_id=?",row.get("douyin_id"));
            JSONObject publisher=publishers.isEmpty()?new JSONObject():JSON.parseObject(publishers.get(0).get("json_string").toString());
            boolean publisherSaved=!publisher.isEmpty() && file(publisher.getString("zhuye")) && text(publisher.get("id"));
            check.put("publisherSaved",publisherSaved);check.put("publisherNickname",publisher.get("nickname"));
            var comments=local.jdbc.queryForList("select * from comment where uid=? order by id",uid);
            int profiles=0;
            for(var comment:comments)if(text(comment.get("user_uid")) && text(comment.get("profile_text")) && file((String)comment.get("zhuye")))profiles++;
            boolean commentFile=file((String)row.get("json_path"));
            JSONObject commentResult=commentFile?JSON.parseObject(Files.readString(resolve((String)row.get("json_path")))):new JSONObject();
            int captured=commentResult.getJSONArray("comments")==null?0:commentResult.getJSONArray("comments").size();
            boolean mediaSaved=commentResult.getJSONArray("comments")==null || commentResult.getJSONArray("comments").stream().allMatch(item->{
                JSONObject comment=(JSONObject)item;return !comment.containsKey("media_type") || file(comment.getString("comment_image_path"));
            });
            boolean commentsSaved=commentFile && commentResult.getBooleanValue("collection_finished") && captured==comments.size()
                    && (captured>0 || data.getLongValue("comments_count")==0 || data.getBooleanValue("comments_disabled") || data.getBooleanValue("comments_complete"));
            check.put("commentsSaved",commentsSaved);check.put("commentsCount",comments.size());check.put("capturedCommentsCount",captured);
            check.put("commentProfilesSaved",profiles);check.put("commentsComplete",data.get("comments_complete"));check.put("commentsEndReason",data.get("comments_end_reason"));
            check.put("commentFile",row.get("json_path"));check.put("collectionErrors",data.get("collection_errors"));
            check.put("commentMediaSaved",mediaSaved);
            check.put("passed",recording && publisherSaved && commentsSaved && profiles==comments.size() && mediaSaved);
            checks.put(uid,check);versions.put(uid,raw);
            Files.writeString(root.resolve("audit").resolve(uid.replace(':','_')+".json"),JSON.toJSONString(check,true));
            Files.writeString(root.resolve("video-audit.json"),JSON.toJSONString(checks.values(),true));
            System.out.println("LIVE_VIDEO_AUDIT="+JSON.toJSONString(check));
        }
        void status(String stage) throws Exception {
            Map<String,Object> status=new LinkedHashMap<>();status.put("updatedAt",Instant.now().toString());status.put("stage",stage);
            status.put("auditedVideos",checks.size());status.put("passedVideos",checks.values().stream().filter(check->Boolean.TRUE.equals(check.get("passed"))).count());
            Path next=root.resolve("status.next.json");Files.writeString(next,JSON.toJSONString(status,true));
            Files.move(next,root.resolve("status.json"),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }
        boolean file(String path){try{return text(path) && Files.isRegularFile(resolve(path)) && Files.size(resolve(path))>0;}catch(Exception error){return false;}}
        Path resolve(String path){return path.startsWith("/profile/")?root.resolve(path.substring(9)):Path.of(path);}
        static boolean text(Object value){return value!=null && !value.toString().isBlank();}
    }
}
