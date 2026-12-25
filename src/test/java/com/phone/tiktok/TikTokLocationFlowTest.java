package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.common.config.RuoYiConfig;
import com.phone.module.domain.AddressVideo;
import com.phone.module.service.TikTokStorageService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokLocationFlowTest {
    @TempDir Path directory;
    Object previousOutput;
    final Map<String,String> settings=new HashMap<>();
    @BeforeEach void setup() {
        previousOutput=ReflectionTestUtils.getField(RuoYiConfig.class,"profile");new RuoYiConfig().setProfile(directory.toString());
        for(String name:List.of("TIKTOK_LOCATION_MAX_POSTS","TIKTOK_LOCATION_REVIEW_LIMIT")) {
            settings.put(name,System.getProperty(name));System.setProperty(name,"0");
        }
    }
    @AfterEach void restore() {
        ReflectionTestUtils.setField(RuoYiConfig.class,"profile",previousOutput);
        settings.forEach((name,value)->{if(value==null)System.clearProperty(name);else System.setProperty(name,value);});
    }

    @Test void unreadableReviewsReturnToTheAddressAndPostsContinueUntilTheEnd() throws Exception {
        var fixture=new Flow(3,10,false);
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertTrue(fixture.returnedFromReviews);assertEquals(3,result.videos().size());
        assertEquals(false,fixture.info.get("reviews_complete"));assertTrue(fixture.info.containsKey("reviews_error"));
        assertEquals(true,fixture.info.get("posts_complete"));assertEquals("posts_feed_end",fixture.info.get("posts_end_reason"));
        assertFalse(result.complete(),"评价读不到不能伪报所有数据完整，但不能阻断 Posts");
        verify(fixture.session,times(3)).collectComments(anyMap(),anyString(),eq(fixture.storage),eq("publisher"));
    }

    @Test void postsContinuePast101WithoutRequiringEveryVideoToHaveALocationBadge() throws Exception {
        var fixture=new Flow(105,0,true);
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertEquals(105,result.videos().size());assertEquals(105,fixture.saved.size());assertTrue(result.complete());
        assertEquals("105",fixture.info.get("works_count"));assertEquals(false,fixture.info.get("works_count_capped"));
        assertEquals(true,fixture.info.get("posts_complete"));
        assertTrue(result.videos().stream().allMatch(video->Boolean.FALSE.equals(video.get("video_location_matches"))));
        verify(fixture.location,times(105)).next();
    }

    @Test void reviewViewAllCollectsMoreThan2000ReviewsByDefault() throws Exception {
        var fixture=new Flow(0,2001,true);
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertEquals(2001,((List<?>)fixture.info.get("comments")).size());
        assertEquals(true,fixture.info.get("reviews_complete"));assertEquals("review_count",fixture.info.get("reviews_end_reason"));
        assertTrue(fixture.returnedFromReviews);assertTrue(result.complete());
        assertEquals("explicit_empty_posts",fixture.info.get("posts_end_reason"));
    }

    @Test void explicitlyConfiguredSamplesDoNotClaimToReachTheEnd() throws Exception {
        System.setProperty("TIKTOK_LOCATION_MAX_POSTS","2");System.setProperty("TIKTOK_LOCATION_REVIEW_LIMIT","1");
        var fixture=new Flow(5,3,true);
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertEquals(2,result.videos().size());assertEquals(1,((List<?>)fixture.info.get("comments")).size());
        assertEquals(false,fixture.info.get("posts_complete"));assertEquals("configured_limit",fixture.info.get("posts_end_reason"));
        assertEquals(false,fixture.info.get("reviews_complete"));assertEquals("-1",fixture.info.get("works_count"));
        assertFalse(result.complete());
    }

    @Test void failedRecordingStillCollectsCommentsAndProcessesEveryFollowingPost() throws Exception {
        var fixture=new Flow(3,0,true);
        doThrow(new IllegalStateException("录屏合并失败")).when(fixture.session).record(anyMap(),anyString());
        var result=fixture.location.crawl("SENSO-JI","地址,视频,评论",fixture.storage);
        assertEquals(3,result.videos().size());assertEquals(true,fixture.info.get("posts_complete"));assertFalse(result.complete());
        verify(fixture.session,times(3)).record(anyMap(),anyString());
        verify(fixture.session,times(3)).collectComments(anyMap(),anyString(),eq(fixture.storage),eq("publisher"));
    }

    @Test void unchangedPlayerIsNotMistakenForSuccessfullyExhaustingTheFeed() throws Exception {
        var fixture=new Flow(3,0,true);doNothing().when(fixture.location).next();
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertEquals(1,result.videos().size());assertFalse(result.complete());
        assertEquals(false,fixture.info.get("posts_complete"));assertEquals("navigation_stalled",fixture.info.get("posts_end_reason"));
        assertEquals("-1",fixture.info.get("works_count"));verify(fixture.location,times(3)).next();
    }

    @Test void aFeedReturningToItsFirstPostFinishesWithoutCollectingTheSameCommentsAgain() throws Exception {
        var fixture=new Flow(3,0,true);
        doAnswer(call->{fixture.post=(fixture.post+1)%3;return null;}).when(fixture.location).next();
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertTrue(result.complete());assertEquals(3,result.videos().size());
        assertEquals("posts_feed_cycle",fixture.info.get("posts_end_reason"));
        verify(fixture.session,times(3)).collectComments(anyMap(),anyString(),eq(fixture.storage),eq("publisher"));
    }

    @Test void anExplicitEndMessageFinishesThePostsFeed() throws Exception {
        var fixture=new Flow(2,0,true);
        doAnswer(call->{if(++fixture.post>=2)fixture.state="end";return null;}).when(fixture.location).next();
        var result=fixture.location.crawl("SENSO-JI","地址,评论",fixture.storage);
        assertTrue(result.complete());assertEquals(2,result.videos().size());
        assertEquals("posts_feed_end",fixture.info.get("posts_end_reason"));
    }

    final class Flow {
        final TikTokCrawler session=mock(TikTokCrawler.class);
        final TikTokDevice device=mock(TikTokDevice.class);
        final TikTokStorageService storage=mock(TikTokStorageService.class);
        final Map<String,Object> info=new LinkedHashMap<>();
        final Map<String,AddressVideo> saved=new LinkedHashMap<>();
        final TikTokLocationCrawler location;
        final int postCount,reviewCount;final boolean readable;
        String state="detail";int post,reviewPage;boolean returnedFromReviews;

        Flow(int postCount,int reviewCount,boolean readable) throws Exception {
            this.postCount=postCount;this.reviewCount=reviewCount;this.readable=readable;
            info.put("address","SENSO-JI");info.put("comments_count",Integer.toString(reviewCount));info.put("works_count","-1");
            when(device.width()).thenReturn(1080);when(device.height()).thenReturn(1920);
            when(session.page()).thenAnswer(call->page());
            when(session.await(any(),anyString(),anyLong())).thenAnswer(call->{
                java.util.function.Predicate<TikTokUi> ready=call.getArgument(0);
                if(!ready.test(page()))throw new IllegalStateException("评价页暂无可读内容");return page();
            });
            when(session.runStep(anyMap(),anyString(),any())).thenAnswer(call->{
                Map<String,Object> data=call.getArgument(0);
                try {call.getArgument(2,TikTokCrawler.CollectionStep.class).run();return true;}
                catch(Exception error){if(TikTokCollectionRecovery.mustStop(error))throw error;TikTokCollectionRecovery.record(data,call.getArgument(1),error);return false;}
            });
            when(session.readStep(anyMap(),anyString(),any(),any())).thenAnswer(call->{
                try{return call.getArgument(2,TikTokCrawler.CollectionRead.class).get();}
                catch(Exception error){if(TikTokCollectionRecovery.mustStop(error))throw error;return call.getArgument(3);}
            });
            when(session.currentVideo()).thenAnswer(call->new TikTokCrawler.VideoIdentity(Long.toString(1234567890123456789L+post),"publisher","",false));
            when(session.metadata(any())).thenAnswer(call->new LinkedHashMap<>(Map.of("comments_count","0")));
            when(session.screenshot(any())).thenReturn("/profile/test.png");
            doAnswer(call->{state="reviews";return null;}).when(session).tap(any());
            doAnswer(call->{returnedFromReviews=true;state="detail";return null;}).when(session).back();
            doAnswer(call->{Map<String,Object> data=call.getArgument(0);data.put("comments",List.of());data.put("comment_collection_finished",true);data.put("comments_complete",true);return null;})
                    .when(session).collectComments(anyMap(),anyString(),any(),anyString());
            when(storage.locationVideos(anyString())).thenAnswer(call->new ArrayList<>(saved.values()));
            doAnswer(call->{Map<String,Object> data=call.getArgument(2);var row=new AddressVideo();row.setUid(data.get("uid").toString());row.setDouyinId("tiktok:publisher");row.setJsonString(JSON.toJSONString(data));saved.put(row.getUid(),row);return null;})
                    .when(storage).saveLocationVideo(anyString(),anyString(),anyMap());
            location=spy(new TikTokLocationCrawler(session,device,"device",directory));
            doReturn(info).when(location).open("SENSO-JI");
            doAnswer(call->{assertEquals("detail",state,"获取不到 Reviews 也必须先返回地址页再进入 Posts");state=postCount==0?"detail":"video";return postCount>0;}).when(location).enterPosts("SENSO-JI");
            doAnswer(call->{reviewPage++;return null;}).when(location).swipe(anyBoolean());
            doAnswer(call->{post++;if(post>=postCount)state="detail";return null;}).when(location).next();
        }

        TikTokUi page() {
            String body;
            if(state.equals("end"))body="<n text='No more posts'/>";
            else if(state.equals("video"))body="<n resource-id='app:id/cn1' text='0'/><n resource-id='app:id/desc' text='post-"+post+"'/>";
            else if(state.equals("reviews")) {
                StringBuilder rows=new StringBuilder("<n text='Reviews'/>");
                if(readable)for(int index=reviewPage*10;index<Math.min(reviewCount,reviewPage*10+10);index++)
                    rows.append("<row><n resource-id='app:id/review_author' text='Visitor_").append(index).append("'/><n resource-id='app:id/review_date' text='12-25'/><n resource-id='app:id/review_text' text='review-").append(index).append("'/></row>");
                body=rows.toString();
            } else body="<n resource-id='app:id/lwx' text='SENSO-JI' bounds='[100,100][600,200]'/><n resource-id='app:id/lue' text='Tokyo'/><n resource-id='app:id/lfz' text='View all' clickable='true' bounds='[20,500][800,560]'/><n text='Posts'/>";
            return new TikTokUi("<hierarchy>"+body+"</hierarchy>");
        }
    }
}
