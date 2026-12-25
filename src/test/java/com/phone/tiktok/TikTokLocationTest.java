package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.module.domain.VideoTags;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokLocationTest {
    @TempDir Path directory;
    @Test void locationNamesHaveAnIndependentNamespaceAndNeverBecomeUsernames(){
        assertEquals("tiktok:place:SENSO-JI",TikTokLocationIdentity.key("SENSO-JI"));
        assertEquals("SENSO-JI",TikTokLocationIdentity.query("tiktok:place:Tokyo|SENSO-JI"));
        assertEquals("tiktok:place:SENSO-JI",TikTokLocationIdentity.key("tiktok:place:SENSO-JI"));
        assertThrows(IllegalArgumentException.class,()->TikTokIdentity.username("SENSO-JI"));
        assertFalse(TikTokLocationIdentity.matches("","SENSO-JI"));
    }
    @Test void reviewsAndActivityCountsAreNeverInterpretedAsPostCounts(){
        var ui=new TikTokUi("<hierarchy><n resource-id='app:id/lwx' text='SENSO-JI' bounds='[300,210][700,268]'/><n resource-id='app:id/lxq' text='4.4'/>"
                +"<n resource-id='app:id/lxl' text='on TikTok (772 reviews)'/><n resource-id='app:id/lue' text='Taito, Tokyo, Japan'/><n text='View all (89)'/></hierarchy>");
        var profile=TikTokLocationUi.profile(ui,"SENSO-JI");
        assertEquals("772",profile.get("comments_count"));assertEquals("-1",profile.get("works_count"));assertEquals("4.4",profile.get("score"));
        assertEquals("Taito, Tokyo, Japan",profile.get("region"));
    }
    @Test void onlyPostsCardsAreSelectedAndTheirVideoMustRetainTheExpectedPlace(){
        var ui=new TikTokUi("<hierarchy><n resource-id='app:id/cover' bounds='[0,100][300,400]' text='Review photo'/><n text='Activities'/>"
                +"<n resource-id='app:id/qqq' bounds='[360,800][720,1200]' content-desc='Second post'/><n resource-id='app:id/qqq' bounds='[0,800][360,1200]' content-desc='First post'/></hierarchy>");
        assertEquals(2,TikTokLocationUi.posts(ui).size());assertEquals("First post",TikTokUi.label(TikTokLocationUi.posts(ui).get(0)));
        assertTrue(TikTokLocationUi.videoAt(new TikTokUi("<hierarchy><n resource-id='app:id/cn1' text='4'/><n resource-id='app:id/sbh' text='SENSO-JI'/></hierarchy>"),"SENSO-JI"));
        assertFalse(TikTokLocationUi.videoAt(new TikTokUi("<hierarchy><n resource-id='app:id/cn1' text='4'/><n resource-id='app:id/sbh' text='Other place'/></hierarchy>"),"SENSO-JI"));
    }
    @Test void parsesReviewAuthorsDatesAndActualTextWithoutTreatingThemAsVideoComments(){
        var ui=new TikTokUi("<hierarchy><row><n resource-id='app:id/kd1' text='Visitor'/><n resource-id='app:id/dh7' text='11-16'/><n resource-id='app:id/text' text='Actual review… more'/></row></hierarchy>");
        var rows=TikTokLocationUi.reviews(ui);assertEquals(1,rows.size());assertEquals("Visitor",rows.get(0).get("nickname"));
        assertEquals("11-16",rows.get(0).get("time"));assertEquals(false,rows.get(0).get("content_complete"));
    }
    @Test void actualAddressMappersKeepPublisherPlaceAndCommentRelationsSeparate() throws Exception {
        try(var local=new TikTokLocalStore(directory.resolve("location"))) {
            local.jdbc.update("insert into account(douyin_id,json_string) values('SENSO-JI','DOUYIN_LOCATION')");
            local.storage.saveLocation("192.168.0.27:5555","SENSO-JI",Map.of("address","SENSO-JI","score","4.4","comments_count","772"));
            var data=new LinkedHashMap<String,Object>();data.put("raw_id","1234567890123456789");data.put("author","actual.publisher");data.put("video_index",1);
            data.put("comment_collection_finished",true);data.put("comments",List.of(Map.of("nickname","Commenter","text","Actual video comment","time","1d")));
            local.storage.saveLocationVideo("192.168.0.27:5555","SENSO-JI",data);local.storage.saveLocationVideo("192.168.0.27:5555","SENSO-JI",data);
            assertEquals(1,local.jdbc.queryForObject("select count(*) from address_video",Integer.class));
            assertEquals("tiktok:actual.publisher",local.jdbc.queryForObject("select douyin_id from address_video",String.class));
            assertEquals("tiktok:place:SENSO-JI",local.jdbc.queryForObject("select address from address_video",String.class));
            assertEquals(1,local.jdbc.queryForObject("select count(*) from comment",Integer.class));assertEquals(0,local.jdbc.queryForObject("select count(*) from video",Integer.class));
            assertEquals("DOUYIN_LOCATION",local.jdbc.queryForObject("select json_string from account where douyin_id='SENSO-JI'",String.class));
            assertTrue(TikTokStorageService.complete(local.storage.locationVideos("SENSO-JI").get(0),"评论"));
            assertEquals(1,JSON.parseObject(local.storage.locationVideos("SENSO-JI").get(0).getJsonString()).getIntValue("comments_imported_count"));
        }
    }
    @Test void namespaceRoutingAcceptsHyphenatedLocationsOnTheTikTokDevice(){
        var task=new VideoTags();task.setDevId(DeviceProfiles.tiktokSerial());task.setTags("地址,视频,评论");task.setDouyinId("SENSO-JI");
        new TikTokTaskRouter(mock(TikTokTaskService.class)).namespaceNewTask(task);assertEquals("tiktok:place:SENSO-JI",task.getDouyinId());
    }
    @Test void unidentifiedPublisherAndLocalIdStillKeepLocationVideoAndComments() throws Exception {
        try(var local=new TikTokLocalStore(directory.resolve("unknown-publisher"))) {
            String id=TikTokIdentity.localVideoId();
            Map<String,Object> data=new LinkedHashMap<>();data.put("raw_id",id);data.put("author","");data.put("video_index",1);
            data.put("video_id_source","local_capture");data.put("platform_video_id","");data.put("comment_collection_finished",true);
            data.put("comments",List.of(Map.of("nickname","Visitor","text","实际地点作品评论")));
            local.storage.saveLocationVideo("device","SENSO-JI",data);
            var row=local.storage.locationVideos("SENSO-JI").get(0);
            assertEquals("tiktok:"+id,row.getUid());assertNull(row.getDouyinId());
            assertEquals(1,local.jdbc.queryForObject("select count(*) from comment",Integer.class));
            assertTrue(TikTokStorageService.complete(row,"评论"));
            assertFalse(TikTokStorageService.complete(row,"基本信息"));
        }
    }
    @Test void inaccessibleSearchCardsRequireAnExactDetailMatchBeforeAcceptingThePlace() throws Exception {
        var search=new TikTokUi("<hierarchy><n text='Places' selected='true' bounds='[769,114][898,174]'/><n resource-id='app:id/esy' text='SENSO-JI'/></hierarchy>");
        var wrong=new TikTokUi("<hierarchy><n resource-id='app:id/lwx' text='Other temple' bounds='[300,210][700,268]'/><n resource-id='app:id/lue' text='Tokyo'/></hierarchy>");
        var expected=new TikTokUi("<hierarchy><n resource-id='app:id/lwx' text='SENSO-JI' bounds='[300,210][700,268]'/><n resource-id='app:id/lue' text='Taito, Tokyo, Japan'/></hierarchy>");
        var current=new java.util.concurrent.atomic.AtomicReference<>(search);
        var session=mock(TikTokCrawler.class);var device=mock(TikTokDevice.class);
        when(device.width()).thenReturn(1080);when(device.height()).thenReturn(1920);
        when(session.page()).thenAnswer(call->current.get());
        when(session.await(any(),anyString(),anyLong())).thenAnswer(call->{
            java.util.function.Predicate<TikTokUi> ready=call.getArgument(0);
            assertTrue(ready.test(current.get()),call.getArgument(1,String.class));return current.get();
        });
        doAnswer(call->{current.set(wrong);return null;}).when(session).shell("input","tap","360","241");
        doAnswer(call->{current.set(expected);return null;}).when(session).shell("input","tap","360","376");
        doAnswer(call->{current.set(search);return null;}).when(session).back();
        when(session.screenshot(any())).thenReturn("/profile/tiktok/images/location.png");
        String previous=System.getProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS");System.setProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS","0");
        try {
            var profile=new TikTokLocationCrawler(session,device,"192.168.0.27:5555",directory).open("SENSO-JI");
            assertEquals("SENSO-JI",profile.get("address"));assertEquals("Taito, Tokyo, Japan",profile.get("region"));
            verify(session).back();verify(session,times(1)).screenshot(any());
        }finally{if(previous==null)System.clearProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS");else System.setProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS",previous);}
    }
}
