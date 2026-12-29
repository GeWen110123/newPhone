package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.module.domain.VideoTags;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokLocationTest {
    @TempDir Path directory;
    @Test void locationNamesUseRawValuesAndNeverBecomeUsernames(){
        assertEquals("SENSO-JI",TikTokLocationIdentity.key("SENSO-JI"));
        assertEquals("SENSO-JI",TikTokLocationIdentity.query("tiktok:place:Tokyo|SENSO-JI"));
        assertEquals("SENSO-JI",TikTokLocationIdentity.key("tiktok:place:SENSO-JI"));
        assertThrows(IllegalArgumentException.class,()->TikTokIdentity.username("SENSO-JI"));
        assertFalse(TikTokLocationIdentity.matches("","SENSO-JI"));
    }
    @Test void reviewsAndActivityCountsAreNeverInterpretedAsPostCounts(){
        var ui=new TikTokUi("<hierarchy><n resource-id='app:id/lwx' text='SENSO-JI' bounds='[300,210][700,268]'/><n resource-id='app:id/lxq' text='4.4'/>"
                +"<n resource-id='app:id/lxl' text='on TikTok (772 reviews)'/><n resource-id='app:id/lue' text='Taito, Tokyo, Japan'/><n text='View all (89)'/></hierarchy>");
        var profile=TikTokLocationUi.profile(ui,"SENSO-JI");
        assertEquals("772",profile.get("comments_count"));assertEquals("-1",profile.get("works_count"));assertEquals("4.4",profile.get("score"));
        assertEquals("Taito, Tokyo, Japan",profile.get("region"));
        assertEquals("",profile.get("nickname"));assertEquals("SENSO-JI",profile.get("id"));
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
    @Test void allReviewsEntryCannotBeConfusedWithActivitiesOrPreviewReviews() {
        var ui=new TikTokUi("<hierarchy><n text='Activities'/><n text='View all (95)'/><n text='Reviews'/><row><n resource-id='app:id/kd1' text='Visitor'/><n resource-id='app:id/dh7' text='12-25'/><n resource-id='app:id/text' text='preview review'/></row><n resource-id='app:id/lfz' text='View all'/></hierarchy>");
        assertEquals("app:id/lfz",TikTokLocationUi.reviewEntry(ui).orElseThrow().getAttribute("resource-id"));
        assertFalse(TikTokLocationUi.reviewListReady(ui));
    }
    @Test void postsGridCanOpenAfterItsSectionTitleScrollsOffScreen() throws Exception {
        var session=mock(TikTokCrawler.class);var device=mock(TikTokDevice.class);
        when(device.width()).thenReturn(1080);when(device.height()).thenReturn(1920);
        var grid=new TikTokUi("<hierarchy><n resource-id='app:id/kd1' text='SENSO-JI' bounds='[300,50][700,100]'/><n resource-id='app:id/qqq' bounds='[0,180][360,700]'/></hierarchy>");
        var player=new TikTokUi("<hierarchy><n resource-id='app:id/cn1' text='0'/></hierarchy>");
        var playing=new java.util.concurrent.atomic.AtomicBoolean();
        when(session.page()).thenAnswer(call->playing.get()?player:grid);
        doAnswer(call->{Element card=call.getArgument(0);assertTrue(TikTokLocationUi.id(card,"qqq"));playing.set(true);return null;}).when(session).tap(any());
        when(session.await(any(),anyString(),anyLong())).thenAnswer(call->{
            java.util.function.Predicate<TikTokUi> ready=call.getArgument(0);assertTrue(ready.test(player));return player;
        });
        assertTrue(new TikTokLocationCrawler(session,device,"device",directory).enterPosts("SENSO-JI"));
        verify(session,times(1)).tap(any());
    }
    @Test void actualAddressMappersKeepPublisherPlaceAndCommentRelationsSeparate() throws Exception {
        try(var local=new TikTokLocalStore(directory.resolve("location"))) {
            local.jdbc.update("insert into account(douyin_id,json_string) values('Other location','DOUYIN_LOCATION')");
            local.storage.saveLocation("192.168.0.27:5555","SENSO-JI",Map.of("address","SENSO-JI","score","4.4","comments_count","772"));
            var data=new LinkedHashMap<String,Object>();data.put("raw_id","1234567890123456789");data.put("author","actual.publisher");data.put("video_index",1);
            data.put("comment_collection_finished",true);data.put("comments",List.of(Map.of("nickname","Commenter","text","Actual video comment","time","1d")));
            local.storage.saveLocationVideo("192.168.0.27:5555","SENSO-JI",data);local.storage.saveLocationVideo("192.168.0.27:5555","SENSO-JI",data);
            assertEquals(1,local.jdbc.queryForObject("select count(*) from address_video",Integer.class));
            assertEquals("actual.publisher",local.jdbc.queryForObject("select douyin_id from address_video",String.class));
            assertEquals("SENSO-JI",local.jdbc.queryForObject("select address from address_video",String.class));
            assertEquals(1,local.jdbc.queryForObject("select count(*) from comment",Integer.class));assertEquals(0,local.jdbc.queryForObject("select count(*) from video",Integer.class));
            assertEquals("DOUYIN_LOCATION",local.jdbc.queryForObject("select json_string from account where douyin_id='Other location'",String.class));
            assertTrue(TikTokStorageService.complete(local.storage.locationVideos("SENSO-JI").get(0),"评论"));
            assertEquals(1,JSON.parseObject(local.storage.locationVideos("SENSO-JI").get(0).getJsonString()).getIntValue("comments_imported_count"));
        }
    }
    @Test void namespaceRoutingAcceptsHyphenatedLocationsOnTheTikTokDevice(){
        var task=new VideoTags();task.setDevId(DeviceProfiles.tiktokSerial());task.setTags("地址,视频,评论");task.setDouyinId("SENSO-JI");
        new TikTokTaskRouter(mock(TikTokTaskService.class),TikTokTestExecutors.direct()).namespaceNewTask(task);assertEquals("SENSO-JI",task.getDouyinId());
    }
    @Test void unidentifiedPublisherAndLocalIdStillKeepLocationVideoAndComments() throws Exception {
        try(var local=new TikTokLocalStore(directory.resolve("unknown-publisher"))) {
            String id=TikTokIdentity.localVideoId();
            Map<String,Object> data=new LinkedHashMap<>();data.put("raw_id",id);data.put("author","");data.put("video_index",1);
            data.put("video_id_source","local_capture");data.put("platform_video_id","");data.put("comment_collection_finished",true);
            data.put("comments",List.of(Map.of("nickname","Visitor","text","实际地点作品评论")));
            local.storage.saveLocationVideo("device","SENSO-JI",data);
            var row=local.storage.locationVideos("SENSO-JI").get(0);
            assertEquals(id,row.getUid());assertNull(row.getDouyinId());
            assertEquals(1,local.jdbc.queryForObject("select count(*) from comment",Integer.class));
            assertTrue(TikTokStorageService.complete(row,"评论"));
            assertFalse(TikTokStorageService.complete(row,"基本信息"));
        }
    }
    @ParameterizedTest
    @ValueSource(strings={"SENSO-JI","SENSO-JI · View","SENSO-JI・View","SENSO-JI · 查看"})
    void actualVideoLocationLabelsMatchWithoutTreatingCaptionsAsAddresses(String label) {
        var ui=new TikTokUi("<hierarchy><n resource-id='app:id/cn1' text='0'/><n resource-id='app:id/lyg' text='"+label+"'/></hierarchy>");
        assertTrue(TikTokLocationUi.videoAt(ui,"SENSO-JI"));
        assertFalse(TikTokLocationUi.videoAt(ui,"SENSO-JI 2"));
        assertFalse(TikTokLocationUi.videoAt(new TikTokUi("<hierarchy><n resource-id='app:id/cn1' text='0'/><n resource-id='app:id/lyg' text='Other place'/><n resource-id='app:id/desc' text='SENSO-JI'/></hierarchy>"),"SENSO-JI"));
        assertFalse(TikTokLocationUi.videoAt(new TikTokUi("<hierarchy><n resource-id='app:id/cn1' text='0'/><n resource-id='app:id/desc' text='SENSO-JI · View'/></hierarchy>"),"SENSO-JI"));
    }

    @Test void topVideoRouteRejectsWrongBadgesAndOnlyOpensTheMatchingLocation() throws Exception {
        var fixture=new TopEntryFixture(false,"wrong_badge");
        var profile=openFixture(fixture);
        assertEquals("SENSO-JI",profile.get("address"));assertEquals("Taito, Tokyo, Japan",profile.get("region"));
        assertEquals("top_video_location",profile.get("location_entry_source"));
        assertEquals("SENSO-JI · View",profile.get("matched_video_location"));
        assertEquals(2,profile.get("top_candidates_checked"));
        assertEquals(List.of(0,1),fixture.videosOpened);assertEquals(List.of(1),fixture.badgesOpened);
        assertTrue(fixture.topSelected);assertEquals(1,fixture.searches);
        verify(fixture.session,times(1)).screenshot(any());
    }

    @ParameterizedTest
    @ValueSource(strings={"wrong_detail","empty_detail"})
    void aMatchingVideoBadgeStillRequiresAnInformativeMatchingDetail(String firstDetail) throws Exception {
        var fixture=new TopEntryFixture(false,firstDetail);
        var profile=openFixture(fixture);
        assertEquals("SENSO-JI",profile.get("address"));assertEquals(2,profile.get("top_candidates_checked"));
        assertEquals(List.of(0,1),fixture.badgesOpened);
        verify(fixture.session,times(1)).screenshot(any());
    }

    @Test void inaccessibleTopThumbnailsStillUseTheVideoBadgeBeforeAcceptingThePlace() throws Exception {
        var fixture=new TopEntryFixture(true,"wrong_badge");
        var profile=openFixture(fixture);
        assertEquals("SENSO-JI",profile.get("address"));assertEquals(List.of(0,1),fixture.videosOpened);
        assertEquals(List.of(1),fixture.badgesOpened);
    }

    @Test void deviceDisconnectionDoesNotTriggerMoreNavigationOrFallbackClicks() throws Exception {
        var fixture=new TopEntryFixture(false,"wrong_badge");
        doThrow(new IllegalStateException("ADB 操作失败: device offline")).when(fixture.session).shell(eq("input"),eq("tap"),anyString(),anyString());
        var error=assertThrows(IllegalStateException.class,()->openFixture(fixture));
        assertTrue(error.getMessage().contains("device offline"));
        verify(fixture.session,never()).back();verify(fixture.session,never()).screenshot(any());
    }

    @Test void waitsForThePlayerBeforeCheckingTheBadgeOrTryingAnotherCard() throws Exception {
        var fixture=new TopEntryFixture(false,"valid");fixture.delayed=true;
        var profile=openFixture(fixture);
        assertEquals(1,profile.get("top_candidates_checked"));
        assertEquals(List.of(0),fixture.videosOpened);assertEquals(List.of(0),fixture.badgesOpened);
    }

    private Map<String,Object> openFixture(TopEntryFixture fixture) throws Exception {
        String previous=System.getProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS");System.setProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS","0");
        try {
            return new TikTokLocationCrawler(fixture.session,fixture.device,"192.168.0.27:5555",directory).open("SENSO-JI");
        }finally{if(previous==null)System.clearProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS");else System.setProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS",previous);}
    }

    private static final class TopEntryFixture {
        final TikTokCrawler session=mock(TikTokCrawler.class);
        final TikTokDevice device=mock(TikTokDevice.class);
        final List<Integer> videosOpened=new ArrayList<>(),badgesOpened=new ArrayList<>();
        final boolean inaccessible;
        final String first;
        String state="home";
        int video,searches;
        boolean topSelected,delayed;

        TopEntryFixture(boolean inaccessible,String first) throws Exception {
            this.inaccessible=inaccessible;this.first=first;
            when(device.width()).thenReturn(720);when(device.height()).thenReturn(1280);
            when(session.page()).thenAnswer(call->page());
            when(session.await(any(),anyString(),anyLong())).thenAnswer(call->{
                java.util.function.Predicate<TikTokUi> ready=call.getArgument(0);
                if(state.equals("opening")) {
                    assertFalse(ready.test(page()),"搜索页仍在跳转时必须等待视频，而不是继续点其他候选");
                    state="video";
                }
                if(!ready.test(page()))throw new IllegalStateException("候选页面不满足："+call.getArgument(1));
                return page();
            });
            doAnswer(call->{assertEquals("SENSO-JI",call.getArgument(0));searches++;state="search";return null;}).when(session).beginSearch(anyString());
            doAnswer(call->{
                Element node=call.getArgument(0);
                if(TikTokUi.label(node).equals("Places"))fail("地址入口不能再点击 Places");
                if(TikTokUi.label(node).equals("Top")){topSelected=true;return null;}
                assertTrue(TikTokLocationUi.id(node,"poi_row"));badgesOpened.add(video);state="detail";return null;
            }).when(session).tap(any());
            doAnswer(call->{
                assertEquals("search",state);assertTrue(topSelected);
                video=Integer.parseInt(call.getArgument(2))<360?0:1;videosOpened.add(video);state=delayed?"opening":"video";return null;
            }).when(session).shell(eq("input"),eq("tap"),anyString(),anyString());
            doAnswer(call->{state=state.equals("detail")?"video":"search";return null;}).when(session).back();
            when(session.screenshot(any())).thenReturn("/profile/tiktok/images/location.png");
        }

        TikTokUi page() {
            String body=switch(state) {
                case "home"->"";
                case "search","opening"->"<n class='android.widget.EditText' text='SENSO-JI' bounds='[80,20][600,70]'/><n text='Top' selected='"+topSelected+"' bounds='[0,100][90,150]'/><n text='Places' bounds='[550,100][700,150]'/>"
                        +(inaccessible?"":"<n class='android.widget.ImageView' resource-id='app:id/cover' bounds='[0,200][360,800]'/><n class='android.widget.ImageView' resource-id='app:id/cover' bounds='[360,200][720,800]'/>");
                case "video"->"<n resource-id='app:id/cn1' text='0'/><n resource-id='app:id/desc' text='SENSO-JI'/><n resource-id='app:id/poi_row' clickable='true' bounds='[20,1000][340,1070]'><n resource-id='app:id/lyg' text='"
                        +(video==0 && first.equals("wrong_badge")?"Other place":"SENSO-JI · View")+"' bounds='[50,1010][230,1050]'/></n>";
                default->"<n resource-id='app:id/lwx' text='"+(video==0 && first.equals("wrong_detail")?"Other temple":"SENSO-JI")+"' bounds='[200,210][600,268]'/><n resource-id='app:id/lue' text='"
                        +(video==0 && first.equals("empty_detail")?"":"Taito, Tokyo, Japan")+"'/>";
            };
            return new TikTokUi("<hierarchy>"+body+"</hierarchy>");
        }
    }
}
