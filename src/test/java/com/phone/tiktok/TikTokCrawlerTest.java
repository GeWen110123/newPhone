package com.phone.adb;

import com.phone.common.config.RuoYiConfig;
import com.phone.module.domain.Video;
import com.phone.module.service.TikTokStorageService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TikTokCrawlerTest {
    @TempDir Path directory;
    Object previousProfile;
    Map<String, String> previousSettings = new HashMap<>();
    @BeforeEach void output() {
        for (String key : List.of("TIKTOK_BATCH_MAX_VIDEOS", "TIKTOK_COMMENT_LIMIT", "TIKTOK_TRACE_UI", "TIKTOK_COMMENT_PROFILE_ENABLED", "TIKTOK_PROFILE_SCREENSHOT_WAIT_MS")) {
            previousSettings.put(key, System.getProperty(key));
        }
        System.setProperty("TIKTOK_BATCH_MAX_VIDEOS", "10");
        System.setProperty("TIKTOK_COMMENT_LIMIT", "3000");
        System.setProperty("TIKTOK_TRACE_UI", "false");
        System.setProperty("TIKTOK_COMMENT_PROFILE_ENABLED", "false");
        System.setProperty("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS", "0");
        previousProfile = ReflectionTestUtils.getField(RuoYiConfig.class, "profile");
        ReflectionTestUtils.setField(RuoYiConfig.class, "profile", directory.toString());
    }
    @AfterEach void restoreOutput() {
        ReflectionTestUtils.setField(RuoYiConfig.class, "profile", previousProfile);
        previousSettings.forEach((key, value) -> {
            if (value == null) System.clearProperty(key); else System.setProperty(key, value);
        });
    }

    @Test void accountSearchVerifiesInputAndExactProfileBeforeSavingScreenshot() throws Exception {
        var device = new FixtureDevice();
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            Map<String, Object> account = crawler.account("@same.user");
            assertEquals("same.user", account.get("id")); assertEquals("12", account.get("fans_count"));
            assertTrue(account.get("zhuye").toString().startsWith("/profile/"));
            assertTrue(account.get("zhuye").toString().startsWith("/profile/zhuye/"));
            assertTrue(device.commands.stream().anyMatch(args -> args.equals(List.of("input", "text", "same.user"))));
            assertFalse(device.commands.stream().anyMatch(args -> args.contains("force-stop")));
        }
        assertTrue(device.closed);
    }

    @Test void loginScreenFailsExplicitlyAndDoesNotWriteEmptyProfile() throws Exception {
        var device = new FixtureDevice(); device.loginRequired = true;
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            var error = assertThrows(IllegalStateException.class, () -> crawler.account("same.user"));
            assertTrue(error.getMessage().contains("登录"));
        }
        try (var files = Files.walk(directory)) {
            assertEquals(0, files.filter(p -> p.toString().endsWith(".png") || p.toString().endsWith(".json")).count());
        }
    }

    @Test void repostOnlyProfileWaitsForOwnPostsAndCompletesZeroWorkTaskWithLog() throws Exception {
        var device = new FixtureDevice() {
            boolean postsSelected;
            int postReads;
            @Override public String source() {
                if (!stage.equals("profile")) return super.source();
                String body = !postsSelected ? "<n resource-id='app:id/cover' bounds='[0,600][300,1000]'/>"
                        : postReads++ < 3 ? "<n class='android.widget.ProgressBar'/>"
                        : "<n text='No videos yet'/>";
                if(postsSelected && postReads==2) return "<hierarchy><n class='android.widget.ProgressBar'/></hierarchy>";
                return "<hierarchy><n text='@same.user'/><n text='粉丝 12'/><n text='关注 3'/>"
                        + "<n content-desc='Videos' clickable='true' selected='"+postsSelected+"' bounds='[0,500][450,580]'/>"
                        + "<n content-desc='Reposted videos' clickable='true' selected='"+!postsSelected+"'/>"+body+"</hierarchy>";
            }
            @Override public String shell(String... args) {
                String result=super.shell(args);
                if(List.of(args).equals(List.of("input","tap","225","540"))) postsSelected=true;
                return result;
            }
            @Override public byte[] screenshot() {
                assertTrue(postsSelected,"Never save a reposts grid as the account's works");
                assertTrue(postReads>=3,"Wait for the empty-posts message instead of taking a blank screenshot");
                return super.screenshot();
            }
        };
        var storage=mock(TikTokStorageService.class);
        var leases=mock(com.phone.module.service.DeviceLeaseService.class);
        var tasks=mock(com.phone.module.service.IVideoTagsService.class);
        var logs=mock(com.phone.module.service.IRunLogService.class);
        var service=new com.phone.module.service.TikTokTaskService(leases,tasks,logs,storage) {
            @Override protected TikTokCrawler open(String serial) throws Exception {
                return new TikTokCrawler(device,serial,directory);
            }
        };
        var task=new com.phone.module.domain.VideoTags();task.setId(5559L);task.setTags("视频,基本信息,评论");
        service.execute(DeviceProfiles.tiktokSerial(),"tiktok:same.user",task,"test-lock","test-token");
        assertEquals("2",task.getStatus()); verify(tasks).updateVideoTags(task);
        verify(storage,atLeastOnce()).saveAccount(anyString(),eq("same.user"),argThat(profile -> "0".equals(profile.get("works_count"))));
        verify(storage,never()).saveVideo(anyString(),anyString(),anyMap());
        verify(logs).insertRunLog(argThat(log -> log.getRuningDetail().contains("无公开作品") && log.getRuningDetail().contains("数量为 0")));
        assertFalse(device.commands.contains(List.of("input","tap","150","800")),"Do not open someone else's repost");
        assertTrue(device.closed);
    }

    @ParameterizedTest
    @ValueSource(strings={"web","grid"})
    void exactProfileCountCompletesAnAlreadyCollectedFivePostAccount(String source) throws Exception {
        var device=new FixtureDevice(){
            @Override public String profileHtml(String username){return source.equals("web")?TikTokWorksCountTest.html(username,"\"statsV2\":{\"videoCount\":\"5\"}"):"<html>Please wait... SlardarWAF</html>";}
            @Override public Boolean scrollProfileGrid(boolean forward){return false;}
            @Override public String source(){
                if(!source.equals("grid") || !stage.equals("profile"))return super.source();
                StringBuilder xml=new StringBuilder("<hierarchy><n text='@same.user'/><n text='粉丝 12'/><n text='关注 3'/><n class='android.widget.GridView'>");
                for(int i=0;i<5;i++){int x=i%3*300,y=600+i/3*400;xml.append("<n resource-id='app:id/cover' bounds='[").append(x).append(',').append(y).append("][").append(x+300).append(',').append(y+400).append("]'/>");}
                return xml.append("</n></hierarchy>").toString();
            }
        };
        System.setProperty("TIKTOK_WORKS_COUNT_SCROLL_WAIT_MS","0");
        var storage=mock(TikTokStorageService.class);List<Video> saved=new ArrayList<>();
        for(int i=0;i<5;i++){var row=new Video();row.setUid("tiktok:"+(1234567890123456789L+i));row.setJsonString("{\"comment_collection_finished\":true}");saved.add(row);}
        when(storage.videos("same.user")).thenReturn(saved);
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var profile=crawler.account("same.user");assertEquals("5",profile.get("works_count"));assertEquals(source.equals("web")?"device_web_profile":"adb_complete_single_page_grid",profile.get("works_count_source"));
            assertTrue(crawler.videos("same.user","评论",profile,storage).complete());
            assertFalse(device.commands.contains(List.of("input","tap","150","800")),"Five already completed posts need no sixth post attempt");
        }finally{System.clearProperty("TIKTOK_WORKS_COUNT_SCROLL_WAIT_MS");}
    }

    @Test void returningToTheProfileAfterTheFifthPostRecountsAndFinishesInsteadOfTimingOut() throws Exception {
        var device=new FixtureDevice(){
            @Override public String source(){String previous=stage;if(videoIndex>=5)stage="profile";try{return super.source();}finally{stage=previous;}}
            @Override public String profileHtml(String username){return TikTokWorksCountTest.html(username,"\"stats\":{\"videoCount\":5}");}
        };
        device.stage="profile";
        var storage=mock(TikTokStorageService.class);List<Video> saved=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(saved));
        doAnswer(call->{Map<String,Object> data=call.getArgument(2);var row=new Video();row.setUid(data.get("uid").toString());row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(data));saved.add(row);return null;}).when(storage).saveVideo(anyString(),anyString(),anyMap());
        var profile=new LinkedHashMap<String,Object>();profile.put("works_count","-1");
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论",profile,storage);
            assertTrue(result.complete());assertEquals(5,saved.size());assertEquals("5",profile.get("works_count"));
            verify(storage).saveAccount(anyString(),eq("same.user"),argThat(info->"5".equals(info.get("works_count"))));
        }
    }

    @Test void unlimitedBatchCollectsTheKnownTargetBeyondTenPosts() throws Exception {
        System.setProperty("TIKTOK_BATCH_MAX_VIDEOS","0");var device=new FixtureDevice();device.stage="profile";
        var storage=mock(TikTokStorageService.class);List<Video> saved=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(saved));
        doAnswer(call->{Map<String,Object> data=call.getArgument(2);var row=new Video();row.setUid(data.get("uid").toString());row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(data));saved.add(row);return null;}).when(storage).saveVideo(anyString(),anyString(),anyMap());
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            assertTrue(crawler.videos("same.user","评论",Map.of("works_count","12"),storage).complete());assertEquals(12,saved.size());
        }
    }

    @ParameterizedTest
    @ValueSource(ints={99,100,101,102,500})
    void exactWebTotalsKeepOneHundredAndClampOnlyLargerValues(int actual) throws Exception {
        var device=new FixtureDevice(){@Override public String profileHtml(String username){return TikTokWorksCountTest.html(username,"\"stats\":{\"videoCount\":"+actual+"}");}};
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var profile=crawler.account("same.user");assertEquals(Integer.toString(Math.min(101,actual)),profile.get("works_count"));assertEquals(actual>100,profile.get("works_count_capped"));
            assertEquals(actual<=100,profile.get("works_count_exact"));
            assertEquals(Integer.toString(actual),profile.get("works_count_actual"));assertEquals(101,profile.get("works_count_limit"));
        }
    }

    @Test void anExistingOneHundredAndOneCompletedPostsEndAnUnknownOrLargerTask() throws Exception {
        var device=new FixtureDevice();device.stage="profile";var storage=mock(TikTokStorageService.class);List<Video> saved=new ArrayList<>();
        for(int i=0;i<101;i++){var row=new Video();row.setUid("tiktok:"+(1234567890123456789L+i));row.setJsonString("{\"comment_collection_finished\":true}");saved.add(row);}
        when(storage.videos("same.user")).thenReturn(saved);
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var unknown=new LinkedHashMap<String,Object>();unknown.put("works_count","-1");
            assertTrue(crawler.videos("same.user","评论",unknown,storage).complete());assertEquals("101",unknown.get("works_count"));
            assertTrue(crawler.videos("same.user","评论",Map.of("works_count","500"),storage).complete());
            assertTrue(device.commands.isEmpty());
        }
    }

    @Test void zeroCommentVideoIgnoresOldCheckpointAndWritesOnlyFinalResult() throws Exception {
        var device = new FixtureDevice(); device.stage = "profile";
        TikTokStorageService storage = mock(TikTokStorageService.class);
        Video saved = new Video(); saved.setUid("tiktok:1234567890123456789"); saved.setJsonString("{\"comments_complete\":true}");
        when(storage.videos("same.user")).thenReturn(List.of(), List.of(saved));
        Files.writeString(directory.resolve("1234567890123456789_comments.json"),
                "{\"comments\":[{\"nickname\":\"old run\",\"text\":\"must not resume\"}],\"complete\":false}");
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            var result = crawler.videos("same.user", "评论,前六条", Map.of("works_count", "1"), storage);
            assertTrue(result.complete()); assertEquals(1, result.videos().size());
            assertEquals(List.of(), result.videos().get(0).get("comments"), "Do not load an earlier run's checkpoint");
            verify(storage).saveVideo(eq(DeviceProfiles.tiktokSerial()), eq("same.user"), argThat(map ->
                    "1234567890123456789".equals(map.get("raw_id")) && Boolean.TRUE.equals(map.get("comments_complete"))));
            Path resultFile=TikTokPaths.comments(directory,DeviceProfiles.tiktokSerial(),"1234567890123456789");
            assertTrue(Files.isRegularFile(resultFile));
            assertTrue(com.alibaba.fastjson.JSON.parseObject(Files.readString(resultFile)).getBooleanValue("collection_finished"));
            assertTrue(Files.readString(directory.resolve("1234567890123456789_comments.json")).contains("must not resume"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"This creator turned off comments","Comments are disabled.","该作者已关闭评论"})
    void disabledCommentsSaveAnEmptyFinishedResultCloseThePanelAndContinue(String notice) throws Exception {
        var device=new FixtureDevice() {
            @Override public String source() {
                if(commentPanel && videoIndex==0)return "<hierarchy><n text='Comments'/><n text='"+notice+"'/></hierarchy>";
                String xml=super.source();
                return videoIndex>0?xml.replace("text='2'","text='0'"):xml;
            }
        };
        device.stage="profile";device.partialComments=true;
        var storage=mock(TikTokStorageService.class);List<Video> saved=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(saved));
        doAnswer(call->{Map<String,Object> data=call.getArgument(2);var row=new Video();row.setUid(data.get("uid").toString());
            row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(data));saved.add(row);return null;
        }).when(storage).saveVideo(anyString(),anyString(),anyMap());
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","2"),storage);
            assertTrue(result.complete());assertEquals(2,result.videos().size());
            var first=result.videos().get(0);
            assertEquals(List.of(),first.get("comments"));assertEquals(true,first.get("comments_complete"));
            assertEquals(true,first.get("comment_collection_finished"));assertEquals(true,first.get("comments_disabled"));
            assertEquals("comments_disabled",first.get("comments_end_reason"));
            assertFalse(first.containsKey("comments_error"));assertFalse(first.containsKey("requires_device_reset"));
            var json=com.alibaba.fastjson.JSON.parseObject(Files.readString(TikTokPaths.comments(directory,DeviceProfiles.tiktokSerial(),"1234567890123456789")));
            assertEquals(0,json.getJSONArray("comments").size());assertTrue(json.getBooleanValue("complete"));
            assertEquals("comments_disabled",json.getString("end_reason"));assertFalse(device.commentPanel);
            assertTrue(device.commands.contains(List.of("input","keyevent","4")));
            assertEquals(1,device.videoIndex);
        }
    }

    @Test void expiredLoginStopsBeforeAnyNavigationOrDataWrite() throws Exception {
        var device = new FixtureDevice(); device.loginRequired = true;
        device.loginMessage = "你的账号已退出登录，请尝试重新登录。";
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            var error = assertThrows(IllegalStateException.class, () -> crawler.account("same.user"));
            assertTrue(error.getMessage().contains("登录状态已失效"));
            assertTrue(device.commands.isEmpty());
        }
    }

    @Test void verificationStopsBeforeAnyNavigationOrDataWrite() throws Exception {
        var device = new FixtureDevice(); device.loginRequired = true;
        device.loginMessage = "Verify to continue:";
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            var error = assertThrows(IllegalStateException.class, () -> crawler.account("same.user"));
            assertTrue(error.getMessage().contains("人工验证"));
            assertTrue(device.commands.isEmpty());
        }
    }

    @Test void reusesExistingSearchFieldWithoutBackingIntoAnotherScreen() throws Exception {
        var device = new FixtureDevice(); device.stage = "search"; device.query = "other.user";
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            assertEquals("same.user", crawler.account("same.user").get("id"));
            assertFalse(device.commands.contains(List.of("input", "keyevent", "4")));
        }
    }

    @Test void relocatesUsersTabAfterSearchCategoriesReorder() throws Exception {
        var device = new FixtureDevice() {
            @Override public String source() {
                if (stage.equals("results")) return "<hierarchy><n text='Users' bounds='[400,114][520,174]'/></hierarchy>";
                if (stage.equals("photos")) return "<hierarchy><n text='Users' bounds='[134,114][254,174]'/></hierarchy>";
                return super.source();
            }
            @Override public String shell(String... args) {
                String result = super.shell(args);
                if (List.of(args).equals(List.of("input", "keyevent", "66"))) stage = "results";
                if (List.of(args).equals(List.of("input", "tap", "460", "144"))) stage = "photos";
                if (List.of(args).equals(List.of("input", "tap", "194", "144"))) stage = "profile";
                return result;
            }
        };
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            assertEquals("same.user", crawler.account("same.user").get("id"));
            assertTrue(device.commands.contains(List.of("input", "tap", "194", "144")));
        }
    }

    @Test void retriesTheExactUserWhenSearchResultsReflowAfterTheFirstTap() throws Exception {
        var device=new FixtureDevice(){
            @Override public String source(){
                if(!Set.of("stale","fresh","freshUsers").contains(stage))return super.source();
                boolean users=!stage.equals("fresh");int y=stage.equals("stale")?200:300;
                return "<hierarchy><n class='android.widget.EditText' text='same.user' bounds='[80,40][700,120]'/>"
                        +"<n text='Users' selected='"+users+"' bounds='[134,114][254,174]'/>"
                        +"<n resource-id='app:id/spw' text='same.user' bounds='[100,"+y+"][300,"+(y+40)+"]'/></hierarchy>";
            }
            @Override public String shell(String... args){
                String result=super.shell(args);
                if(List.of(args).equals(List.of("input","keyevent","66")))stage="stale";
                if(List.of(args).equals(List.of("input","tap","200","220")))stage="fresh";
                if(List.of(args).equals(List.of("input","tap","194","144")))stage="freshUsers";
                if(List.of(args).equals(List.of("input","tap","200","320")))stage="profile";
                return result;
            }
        };
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            assertEquals("same.user",crawler.account("same.user").get("id"));
            assertTrue(device.commands.contains(List.of("input","tap","200","220")));
            assertTrue(device.commands.contains(List.of("input","tap","200","320")));
        }
    }

    @Test void ignoresLauncherSearchAndVideoCommentInputsWhenFindingSearch() throws Exception {
        var device = new FixtureDevice() {
            int observations;
            @Override public String source() {
                observations++;
                if (observations == 1) return "<hierarchy><n package='com.uncube.launcher3' class='android.widget.EditText' "
                        + "text='Search for games and apps' bounds='[80,40][700,120]'/></hierarchy>";
                if (stage.equals("home")) return "<hierarchy><n class='android.widget.EditText' text='Add comment...' bounds='[36,1500][855,1580]'/>"
                        + "<n content-desc='Search' bounds='[800,40][900,120]'/></hierarchy>";
                return super.source();
            }
        };
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            assertEquals("same.user", crawler.account("same.user").get("id"));
            assertTrue(device.commands.contains(List.of("input", "tap", "850", "80")));
            assertFalse(device.commands.contains(List.of("input", "tap", "445", "1540")));
        }
    }

    @Test void cumulativeSixVideoLimitDoesNotOpenDeviceOrAddSeventhVideo() throws Exception {
        var device = new FixtureDevice(); device.stage = "profile";
        List<Video> existing = new ArrayList<>();
        for (int i = 0; i < 6; i++) { Video video = new Video(); video.setUid("tiktok:123456789012345678" + i); video.setJsonString("{\"comments_complete\":true}"); existing.add(video); }
        TikTokStorageService storage = mock(TikTokStorageService.class);
        when(storage.videos("same.user")).thenReturn(existing);
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            var result = crawler.videos("same.user", "评论,前六条", Map.of("works_count", "100"), storage);
            assertTrue(result.complete()); assertTrue(result.videos().isEmpty());
            verify(storage, never()).saveVideo(anyString(), anyString(), anyMap());
            assertTrue(device.commands.isEmpty());
        }
    }

    @Test void sixPartiallyCollectedVideosStopBeforeOpeningSeventhVideo() throws Exception {
        String previousLimit = System.getProperty("TIKTOK_COMMENT_LIMIT");
        System.setProperty("TIKTOK_COMMENT_LIMIT", "1");
        var device = new FixtureDevice(); device.stage = "profile"; device.partialComments = true;
        TikTokStorageService storage = mock(TikTokStorageService.class);
        List<Video> saved = new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call -> List.copyOf(saved));
        doAnswer(call -> {
            Map<String, Object> captured = call.getArgument(2);
            Video row = new Video(); row.setUid(captured.get("uid").toString());
            row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(captured));
            saved.removeIf(old -> old.getUid().equals(row.getUid())); saved.add(row); return null;
        }).when(storage).saveVideo(anyString(), anyString(), anyMap());
        try (var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), directory)) {
            var result = crawler.videos("same.user", "评论,前六条", Map.of("works_count", "-1"), storage);
            assertEquals(6, result.videos().size()); assertEquals(6, saved.size());
            assertTrue(result.complete(), "Six finished passes are done even when individual comment lists are partial"); assertEquals(5, device.videoIndex);
            try(var files=Files.list(directory.resolve("videosDir"))) {
                var artifacts=files.toList();
                var results=artifacts.stream().filter(p->p.getFileName().toString().startsWith("comments_") && p.toString().endsWith(".json")).toList();
                assertEquals(6,results.size());
                assertEquals(6,artifacts.stream().filter(p->p.getFileName().toString().startsWith("capture_") && p.toString().endsWith(".json")).count());
                for(Path file:results) assertTrue(com.alibaba.fastjson.JSON.parseObject(Files.readString(file)).getBooleanValue("collection_finished"), "Files are final one-pass results, never continuation checkpoints");
            }
        } finally {
            if (previousLimit == null) System.clearProperty("TIKTOK_COMMENT_LIMIT");
            else System.setProperty("TIKTOK_COMMENT_LIMIT", previousLimit);
        }
    }

    @Test void aFinishedPartialCommentPassIsNeverOpenedAgain() throws Exception {
        var device=new FixtureDevice(); device.stage="profile";
        var storage=mock(TikTokStorageService.class);
        List<Video> rows=new ArrayList<>();
        for(int i=0;i<6;i++) {
            Video row=new Video(); row.setUid("tiktok:123456789012345678"+i);
            row.setJsonString("{\"comments_complete\":false,\"comment_collection_finished\":true}"); rows.add(row);
        }
        when(storage.videos("same.user")).thenReturn(rows);
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            assertTrue(crawler.videos("same.user","评论,前六条",Map.of("works_count","100"),storage).complete());
            assertTrue(device.commands.isEmpty()); verify(storage,never()).saveVideo(anyString(),anyString(),anyMap());
        }
    }

    @Test void startsWithTopLeftCoverEvenWhenAccessibilityChildrenAreReversed() throws Exception {
        var device=new FixtureDevice() {
            @Override public String source() {
                if(!stage.equals("profile")) return super.source();
                return "<hierarchy><n class='androidx.recyclerview.widget.RecyclerView'>"
                        + "<n class='android.widget.ImageView' bounds='[600,600][900,1000]'/><n class='android.widget.ImageView' bounds='[300,600][600,1000]'/>"
                        + "<n class='android.widget.ImageView' bounds='[0,600][300,1000]'/></n></hierarchy>";
            }
        };
        device.stage="profile";
        var storage=mock(TikTokStorageService.class); Video saved=new Video();saved.setUid("tiktok:1234567890123456789");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            assertTrue(crawler.videos("same.user","前六条",Map.of("works_count","1"),storage).complete());
            assertTrue(device.commands.contains(List.of("input","tap","150","800")));
            assertFalse(device.commands.contains(List.of("input","tap","750","800")));
        }
    }

    @Test void commentFailureFinishesThatPassAndContinuesToNextVideo() throws Exception {
        System.setProperty("TIKTOK_COMMENT_LIMIT","1");
        var device=new FixtureDevice() {
            @Override public String shell(String... args) {
                if(videoIndex==0 && List.of(args).equals(List.of("input","tap","850","550"))) throw new IllegalStateException("comment panel unavailable");
                return super.shell(args);
            }
        };
        device.stage="profile"; device.partialComments=true;
        var storage=mock(TikTokStorageService.class); List<Video> saved=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(saved));
        doAnswer(call->{Map<String,Object> data=call.getArgument(2); Video row=new Video();row.setUid(data.get("uid").toString());
            row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(data));saved.removeIf(old->old.getUid().equals(row.getUid()));saved.add(row);return null;
        }).when(storage).saveVideo(anyString(),anyString(),anyMap());
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","2"),storage);
            assertTrue(result.complete()); assertEquals(2,saved.size());
            var first=com.alibaba.fastjson.JSON.parseObject(saved.get(0).getJsonString());
            assertTrue(first.getBooleanValue("comment_collection_finished"));assertFalse(first.getBooleanValue("comments_complete"));
            assertEquals("comment panel unavailable",first.getString("comments_error"));
        }
    }

    @Test void refreshesCommentRowsAfterProfileReturnBeforeScrolling() throws Exception {
        System.setProperty("TIKTOK_COMMENT_PROFILE_ENABLED", "true");
        System.setProperty("TIKTOK_COMMENT_LIMIT", "2");
        var device = new FixtureDevice() {
            String person;
            boolean reordered;
            int loadingReads;
            @Override public String source() {
                if (person != null) return "<hierarchy><n text='@" + person + "'/><n text='Followers 0'/><n text='Following 0'/><n text='No videos yet'/></hierarchy>";
                if (!commentPanel) return super.source();
                if (reordered && loadingReads++ < 10) return "<hierarchy><n text='Comments'/></hierarchy>";
                String second = reordered ? "gamma" : "beta";
                return "<hierarchy>" + row("alpha", 700) + row(second, 900) + "</hierarchy>";
            }
            String row(String user, int y) {
                return "<row><n resource-id='com.zhiliaoapp.musically:id/user_name' text='" + user + "' bounds='[100,"+y+"][300,"+(y+30)+"]'/>"
                        + "<n resource-id='com.zhiliaoapp.musically:id/comment_text' text='comment "+user+"'/><n text='Reply'/></row>";
            }
            @Override public String shell(String... args) {
                if (List.of(args).equals(List.of("input", "keyevent", "4")) && person != null) {
                    reordered = true; person = null; commentPanel = true; return "";
                }
                String result = super.shell(args);
                if (List.of(args).equals(List.of("input", "tap", "200", "715"))) { person="alpha"; commentPanel=false; }
                if (List.of(args).equals(List.of("input", "tap", "200", "915"))) { person=reordered?"gamma":"beta"; commentPanel=false; }
                return result;
            }
        };
        device.stage="profile"; device.partialComments=true;
        TikTokStorageService storage=mock(TikTokStorageService.class);
        Video saved=new Video(); saved.setUid("tiktok:1234567890123456789"); saved.setJsonString("{\"comments_complete\":true}");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","1"),storage);
            assertTrue(result.complete());
            var rows=(List<Map<String,Object>>)result.videos().get(0).get("comments");
            assertEquals(List.of("alpha","gamma"),rows.stream().map(r->r.get("nickname")).toList());
            assertTrue(rows.stream().allMatch(r->r.get("user_uid")!=null));
        }
    }

    @Test void imageCommentKeepsItsFrameAndAuthorAfterArchival() throws Exception {
        System.setProperty("TIKTOK_COMMENT_PROFILE_ENABLED","true");
        var bytes=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(900,1600,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",bytes);
        var device=new FixtureDevice(){
            boolean person;
            @Override public String source(){
                if(person)return "<hierarchy><n text='@image.user'/><n text='Followers 0'/><n text='Following 0'/><n text='No videos yet'/></hierarchy>";
                if(!commentPanel)return super.source();
                return "<hierarchy><row><n resource-id='x:id/title' text='Image user' bounds='[100,700][300,730]'/>"
                        +"<frame><frame><n class='android.widget.ImageView' resource-id='x:id/cnt' bounds='[100,760][200,860]'/></frame></frame>"
                        +"<n resource-id='x:id/cqa' text='10-21'/><n text='Reply'/></row></hierarchy>";
            }
            @Override public String shell(String... args){
                if(person && List.of(args).equals(List.of("input","keyevent","4"))){person=false;commentPanel=true;return "";}
                String result=super.shell(args);
                if(List.of(args).equals(List.of("input","tap","200","715"))){person=true;commentPanel=false;}
                return result;
            }
            @Override public byte[] screenshot(){return bytes.toByteArray();}
        };
        device.stage="video";
        var video=new LinkedHashMap<String,Object>();video.put("comments_count","1");video.put("raw_id","1234567890123456789");video.put("video_index",1);
        try(var local=new TikTokLocalStore(directory.resolve("media-store"));var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)){
            crawler.collectComments(video,"1234567890123456789",local.storage,"same.user");
            assertEquals(true,video.get("comments_complete"));
            var row=(Map<String,Object>)((List<?>)video.get("comments")).get(0);
            assertEquals("tiktok:image.user",row.get("user_uid"));assertEquals("visible_frame",row.get("media_capture_mode"));
            Path frame=directory.resolve(row.get("comment_image_path").toString().substring("/profile/".length()));
            assertEquals(100,javax.imageio.ImageIO.read(frame.toFile()).getWidth());
            local.storage.saveVideo(DeviceProfiles.tiktokSerial(),"same.user",video);
            var saved=local.jdbc.queryForMap("select comment_text,profile_text,user_uid from comment");
            assertEquals("[图片/动图评论]",saved.get("comment_text"));assertEquals("tiktok:image.user",saved.get("user_uid"));
            assertTrue(saved.get("profile_text").toString().contains(row.get("comment_image_path").toString()));
        }
    }

    @Test void shortShareLinkIsResolvedByTheDeviceBeforeSavingVideo() throws Exception {
        var device=new ShortLinkDevice();device.stage="profile";
        var storage=mock(TikTokStorageService.class);
        var saved=new Video();saved.setUid("tiktok:1234567890123456789");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","前六条",Map.of("works_count","1"),storage);
            assertTrue(result.complete());assertEquals("1234567890123456789",result.videos().get(0).get("raw_id"));
            assertEquals("https://vt.tiktok.com/device-only/",device.resolvedInput);
        }
    }

    @Test void deviceLinkFailureUsesAnExplicitLocalIdAndStillCollectsCurrentVideo() throws Exception {
        var device=new ShortLinkDevice();device.stage="profile";device.networkFailure=true;
        var storage=mock(TikTokStorageService.class);
        List<Video> saved=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(saved));
        doAnswer(call->{
            Map<String,Object> data=call.getArgument(2);var row=new Video();row.setUid(data.get("uid").toString());
            row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(data));saved.add(row);return null;
        }).when(storage).saveVideo(anyString(),anyString(),anyMap());
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","1"),storage);
            assertTrue(result.complete());assertEquals(1,result.videos().size());
            var video=result.videos().get(0);
            assertTrue(video.get("raw_id").toString().matches("local-[a-f0-9]{32}"));
            assertEquals("local_capture",video.get("video_id_source"));assertEquals("",video.get("platform_video_id"));
            assertTrue(video.get("video_id_error").toString().contains("Connect timed out"));
            assertEquals(true,video.get("comment_collection_finished"));
            assertEquals(0,device.videoIndex);assertEquals(1,saved.size());
            assertTrue(Files.isRegularFile(TikTokPaths.comments(directory,DeviceProfiles.tiktokSerial(),video.get("raw_id").toString())));
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"/video/1234567890123456789","https://www.tiktok.com/share?item_id=1234567890123456789",
            "https://www.tiktok.com/share?aweme_id=1234567890123456789","https://www.tiktok.com/embed/1234567890123456789"})
    void missingPublisherAndCanonicalLinkDoNotPreventSavingTheActualVideoId(String link) throws Exception {
        var device=new FixtureDevice() {
            @Override public String source(){return stage.equals("video")?
                    "<hierarchy><n text='"+link+"'/><n resource-id='app:id/cn1' text='0'/></hierarchy>":super.source();}
        };
        device.stage="profile";
        var storage=mock(TikTokStorageService.class);var saved=new Video();saved.setUid("tiktok:1234567890123456789");
        saved.setJsonString("{\"comment_collection_finished\":true}");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","1"),storage);
            assertTrue(result.complete());assertEquals(1,result.videos().size());
            assertEquals("1234567890123456789",result.videos().get(0).get("raw_id"));
            assertEquals("platform",result.videos().get(0).get("video_id_source"));
            assertEquals(true,result.videos().get(0).get("comment_collection_finished"));
            assertEquals(0,device.videoIndex);
            verify(storage).saveVideo(eq(DeviceProfiles.tiktokSerial()),eq("same.user"),anyMap());
        }
    }

    @Test void unparseableResolvedLinkUsesLocalIdWithoutSkippingTheCurrentVideo() throws Exception {
        var device=new ShortLinkDevice();device.stage="video";device.canonical="https://www.tiktok.com/share/unidentified";
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var first=crawler.currentVideo();
            assertTrue(first.id().startsWith("local-"));assertTrue(first.identificationError().contains("作品 ID"));
            assertFalse(device.sharing);assertEquals(0,device.videoIndex);
        }
    }

    @Test void unchangedClipboardNeverReusesThePreviousVideoButStillKeepsTheCurrentCapture() throws Exception {
        var device=new ShortLinkDevice() {
            @Override public String shell(String... args) {
                if(args.length>1 && args[0].equals("am") && args[1].equals("broadcast"))
                    return "Broadcast completed: data=\""+Base64.getEncoder().encodeToString(
                            "https://www.tiktok.com/@old/video/1234567890123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8))+"\"";
                return super.shell(args);
            }
        };
        device.stage="video";
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var identity=crawler.currentVideo();
            assertTrue(identity.id().startsWith("local-"));assertTrue(identity.identificationError().contains("复制链接未更新"));
            assertFalse(device.sharing);assertEquals(0,device.videoIndex);
        }
    }

    @Test void ordinaryScreenshotRecordingAndSaveErrorsStillRunCommentsAndTheNextVideo() throws Exception {
        var device=new FixtureDevice() {
            @Override public byte[] screenshot(){if(videoIndex==0)throw new IllegalStateException("截图文件写入失败");return super.screenshot();}
        };
        device.stage="profile";
        var storage=mock(TikTokStorageService.class);List<Video> saved=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(saved));
        doAnswer(call->{
            Map<String,Object> data=call.getArgument(2);
            if(data.get("raw_id").equals("1234567890123456789"))throw new IllegalStateException("数据库临时不可用");
            var row=new Video();row.setUid(data.get("uid").toString());row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(data));saved.add(row);return null;
        }).when(storage).saveVideo(anyString(),anyString(),anyMap());
        try(var crawler=spy(new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory))) {
            doThrow(new IllegalStateException("FFmpeg 合并失败")).when(crawler).record(anyMap(),anyString());
            var result=crawler.videos("same.user","视频,评论,前六条",Map.of("works_count","2"),storage);
            assertEquals(2,result.videos().size());assertEquals(1,device.videoIndex);
            assertFalse(result.complete(),"失败记录不能伪报为数据完整");
            var first=result.videos().get(0);
            assertEquals(true,first.get("comment_collection_finished"));assertEquals(true,first.get("collection_finished"));
            var errors=(Map<?,?>)first.get("collection_errors");
            assertTrue(errors.containsKey("保存作品截图"));assertTrue(errors.containsKey("录制当前作品"));assertTrue(errors.containsKey("保存当前作品"));
            verify(crawler,times(2)).record(anyMap(),anyString());
            verify(crawler,times(2)).collectComments(anyMap(),anyString(),eq(storage),eq("same.user"));
            assertEquals(1,saved.size());
            var snapshot=com.alibaba.fastjson.JSON.parseObject(Files.readString(directory.resolve("videosDir/capture_1234567890123456789.json")));
            assertTrue(snapshot.getJSONObject("collection_errors").containsKey("保存当前作品"));
            assertTrue(snapshot.getBooleanValue("comment_collection_finished"));
        }
    }

    @Test void emulatorDisconnectionStillStopsBeforeCommentsOrFollowingVideos() throws Exception {
        var device=new FixtureDevice();device.stage="profile";
        var storage=mock(TikTokStorageService.class);when(storage.videos("same.user")).thenReturn(List.of());
        try(var crawler=spy(new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory))) {
            doThrow(new IllegalStateException("ADB 操作失败: device offline")).when(crawler).record(anyMap(),anyString());
            var failure=assertThrows(IllegalStateException.class,()->crawler.videos("same.user","视频,评论,前六条",Map.of("works_count","2"),storage));
            assertTrue(failure.getMessage().contains("device offline"));assertEquals(0,device.videoIndex);
            verify(crawler,never()).collectComments(anyMap(),anyString(),any(),anyString());
            verify(storage,never()).saveVideo(anyString(),anyString(),anyMap());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"video", "photo"})
    void deviceResolvedLinkFromAnotherPublisherStillCollectsCurrentPost(String media) throws Exception {
        var device=new ShortLinkDevice();device.stage="profile";
        device.canonical="https://www.tiktok.com/@another/"+media+"/1234567890123456789";
        var storage=mock(TikTokStorageService.class);
        var saved=new Video();saved.setUid("tiktok:1234567890123456789");saved.setJsonString("{\"comment_collection_finished\":true}");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","1"),storage);
            assertTrue(result.complete());assertEquals(1,result.videos().size());
            var captured=result.videos().get(0);
            assertEquals("1234567890123456789",captured.get("raw_id"));
            assertEquals("same.user",captured.get("author"));
            assertEquals(true,captured.get("comment_collection_finished"));
            assertEquals(true,captured.get("comments_complete"));
            assertEquals("photo".equals(media),"photo".equals(captured.get("media_type")));
            verify(storage).saveVideo(eq(DeviceProfiles.tiktokSerial()),eq("same.user"),same(captured));
            assertEquals(0,device.videoIndex,"必须采集当前作品，不能跳过它");
            assertFalse(device.sharing);
        }
    }

    @Test void differentPublishersDoNotPauseTaskOrPreventFollowingVideosFromBeingSaved() throws Exception {
        var device=new FixtureDevice() {
            @Override public String source() {
                return super.source().replace("/@same.user/video/","/@another/video/");
            }
        };
        device.stage="profile";
        var storage=mock(TikTokStorageService.class);
        List<Video> rows=new ArrayList<>();
        when(storage.videos("same.user")).thenAnswer(call->List.copyOf(rows));
        doAnswer(call->{
            Map<String,Object> captured=call.getArgument(2);
            Video row=new Video();row.setUid(captured.get("uid").toString());
            row.setJsonString(com.alibaba.fastjson.JSON.toJSONString(captured));
            rows.add(row);return null;
        }).when(storage).saveVideo(anyString(),anyString(),anyMap());
        var leases=mock(com.phone.module.service.DeviceLeaseService.class);
        var tasks=mock(com.phone.module.service.IVideoTagsService.class);
        var logs=mock(com.phone.module.service.IRunLogService.class);
        when(leases.keepAlive("key","token")).thenReturn(()->{});
        var worker=spy(new com.phone.module.service.TikTokTaskService(leases,tasks,logs,storage));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            doAnswer(call->crawler.videos("same.user",call.getArgument(2),Map.of("works_count","2"),storage))
                    .when(worker).crawl(anyString(),anyString(),anyString());
            var task=new com.phone.module.domain.VideoTags();task.setId(1L);task.setTags("评论,前六条");
            worker.execute(DeviceProfiles.tiktokSerial(),"same.user",task,"key","token");
            assertEquals("2",task.getStatus());assertEquals(2,rows.size());
            assertEquals(List.of("tiktok:1234567890123456789","tiktok:1234567890123456790"),
                    rows.stream().map(Video::getUid).toList());
            assertEquals(1,device.videoIndex);
            verify(storage,times(2)).saveVideo(eq(DeviceProfiles.tiktokSerial()),eq("same.user"),anyMap());
            verify(tasks).updateVideoTags(task);verify(leases).release("key","token");
            verify(logs,never()).insertRunLog(argThat(log->log.getRuningDetail().contains("采集中断")));
        }
    }

    @Test void aNonScrollableViewportDoesNotClaimAllBadgeCommentsWereCollected() throws Exception {
        var device=new FixtureDevice() {
            @Override public String source() {
                String xml=super.source();
                return commentPanel?xml.replace("</hierarchy>","<n resource-id='app:id/n6r' can-scroll-forward='false'/></hierarchy>"):xml;
            }
        };
        device.stage="profile";device.partialComments=true;
        var storage=mock(TikTokStorageService.class);var saved=new Video();saved.setUid("tiktok:1234567890123456789");
        saved.setJsonString("{\"comment_collection_finished\":true}");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var result=crawler.videos("same.user","评论,前六条",Map.of("works_count","1"),storage);
            assertTrue(result.complete(),"A single finished pass still completes the requested video");
            assertEquals(false,result.videos().get(0).get("comments_complete"));
            assertEquals("stalled",result.videos().get(0).get("comments_end_reason"));
        }
    }

    @Test void closesPersistentSendToSheetWithItsOwnCloseButtonBeforeReadingVideo() throws Exception {
        var device=new ShortLinkDevice() {
            @Override public String source(){return sharing?super.source().replace("</hierarchy>","<n resource-id='app:id/hsg' clickable='true' bounds='[800,600][900,700]'/></hierarchy>"):super.source();}
            @Override public String shell(String... args){
                if(List.of(args).equals(List.of("input","keyevent","4")))fail("Back could leave the video after the sheet dismisses");
                String result=super.shell(args);
                if(List.of(args).equals(List.of("input","tap","450","800")))sharing=true;
                if(List.of(args).equals(List.of("input","tap","850","650")))sharing=false;
                return result;
            }
        };
        device.stage="profile";var storage=mock(TikTokStorageService.class);var saved=new Video();saved.setUid("tiktok:1234567890123456789");
        when(storage.videos("same.user")).thenReturn(List.of(),List.of(saved));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            assertTrue(crawler.videos("same.user","前六条",Map.of("works_count","1"),storage).complete());
            assertFalse(device.sharing);assertTrue(device.commands.contains(List.of("input","tap","850","650")));
        }
    }

    private static class ShortLinkDevice extends FixtureDevice {
        boolean sharing,copied,networkFailure;
        String resolvedInput,canonical="https://www.tiktok.com/@same.user/video/1234567890123456789";
        @Override public String source() {
            if(!stage.equals("video"))return super.source();
            return sharing?"<hierarchy><n text='Copy link' bounds='[300,700][600,900]'/></hierarchy>":
                    "<hierarchy><n resource-id='app:id/cn1' text='0'/><n content-desc='Share video' bounds='[800,650][900,750]'/></hierarchy>";
        }
        @Override public String shell(String... args) {
            if(args.length>1 && args[0].equals("am") && args[1].equals("broadcast")) {
                String value=copied?"https://vt.tiktok.com/device-only/":"previous clipboard";
                return "Broadcast completed: data=\""+Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))+"\"";
            }
            String result=super.shell(args);
            if(List.of(args).equals(List.of("input","tap","850","700")))sharing=true;
            if(List.of(args).equals(List.of("input","tap","450","800"))){sharing=false;copied=true;}
            return result;
        }
        @Override public String resolveShareLink(String text) throws Exception {
            resolvedInput=text;
            if(networkFailure)throw new java.net.SocketTimeoutException("Connect timed out");
            return canonical;
        }
    }

    private static class FixtureDevice implements TikTokDevice {
        String stage = "home";
        String query = "";
        boolean loginRequired;
        String loginMessage = "登录以继续使用搜索功能";
        boolean closed;
        boolean partialComments;
        boolean commentPanel;
        int videoIndex;
        List<List<String>> commands = new ArrayList<>();
        public String source() {
            if (loginRequired) return "<hierarchy><n text='" + loginMessage + "'/></hierarchy>";
            if (commentPanel) return "<hierarchy><row><n resource-id='com.zhiliaoapp.musically:id/user_name' text='User'/>"
                    + "<n resource-id='com.zhiliaoapp.musically:id/comment_text' text='Real comment'/></row></hierarchy>";
            return switch (stage) {
                case "home" -> "<hierarchy><n resource-id='com.zhiliaoapp.musically:id/gk_' clickable='true' bounds='[0,40][100,120]'/>"
                        + "<n resource-id='com.zhiliaoapp.musically:id/gk_' clickable='true' bounds='[800,40][900,120]'/></hierarchy>";
                case "search" -> "<hierarchy><n class='android.widget.EditText' text='" + query + "' bounds='[80,40][700,120]'/></hierarchy>";
                case "profile" -> "<hierarchy><n text='@same.user'/><n text='粉丝 12'/><n text='关注 3'/>"
                        + "<n class='androidx.recyclerview.widget.RecyclerView'><n class='android.widget.ImageView' bounds='[0,600][300,1000]'/></n></hierarchy>";
                default -> "<hierarchy><n content-desc='https://www.tiktok.com/@same.user/video/" + (1234567890123456789L + videoIndex) + "'/>"
                        + "<n resource-id='com.zhiliaoapp.musically:id/cn1' text='" + (partialComments ? 2 : 0) + "'/>"
                        + "<n content-desc='Read or add comments' bounds='[800,500][900,600]'/></hierarchy>";
            };
        }
        public String currentPackage() { return DeviceProfiles.TIKTOK; }
        public void activate(String appPackage) { fail("Already running; should not relaunch"); }
        public String shell(String... arguments) {
            var args = List.of(arguments); commands.add(args);
            if (args.equals(List.of("input", "tap", "850", "80"))) stage = "search";
            if (args.size() == 3 && args.get(1).equals("text")) query = args.get(2);
            if (args.equals(List.of("input", "keyevent", "66"))) stage = "profile";
            if (args.equals(List.of("input", "tap", "150", "800"))) stage = "video";
            if (args.equals(List.of("input", "tap", "850", "550"))) commentPanel = true;
            if (args.equals(List.of("input", "keyevent", "4"))) commentPanel = false;
            if (args.size() > 2 && args.get(1).equals("swipe") && !commentPanel) videoIndex++;
            return "";
        }
        public byte[] screenshot() { return new byte[]{1, 2, 3}; }
        public int width() { return 900; }
        public int height() { return 1600; }
        public void close() { closed = true; }
    }
}
