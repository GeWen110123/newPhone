package com.phone.adb;

import com.phone.module.domain.Video;
import com.phone.module.domain.VideoTags;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TikTokIsolationTest {
    @Test void oldDevicesKeepDouyinPackageAndCapabilities() {
        assertEquals(DeviceProfiles.DOUYIN, DeviceProfiles.appPackage("emulator-5554"));
        assertEquals(DeviceProfiles.DOUYIN, DeviceProfiles.appPackage("192.168.0.88:5555"));
        var original = new AndroidCollector(List.of("adb"));
        assertEquals(DeviceProfiles.DOUYIN, original.capabilities("emulator-5554").getCapability("appPackage"));
        assertEquals(".main.MainActivity", original.capabilities("emulator-5554").getCapability("appActivity"));
        assertEquals(List.of("adb", "-s", "emulator-5554", "get-state"), original.adb("-s", "emulator-5554", "get-state").command());
    }

    @Test void blueStacksUsesIndependentPortsAndPreservesApplicationData() {
        var caps = new TikTokCollector().capabilities(DeviceProfiles.tiktokSerial());
        assertEquals(DeviceProfiles.TIKTOK, caps.getCapability("appPackage"));
        assertEquals("UiAutomator1", caps.getCapability("automationName"));
        assertEquals(4728, caps.getCapability("bootstrapPort"));
        assertEquals(true, caps.getCapability("noReset"));
        assertEquals(false, caps.getCapability("autoLaunch"));
        assertEquals(true, caps.getCapability("suppressKillServer"));
        assertFalse(new AndroidCollector(List.of("adb")).capabilities("emulator-5554").asMap().containsKey("bootstrapPort"));
    }

    @Test void routingDoesNotChangeDouyinArgumentsResultsOrExceptions() throws Exception {
        DouyinVideoService original = mock(DouyinVideoService.class);
        TikTokTaskService tiktok = mock(TikTokTaskService.class);
        List<Map<String, Object>> expected = List.of(Map.of("uid", "original"));
        when(original.crawlSingleAccount("emulator-5554", "same.user", "视频,评论", "地点")) .thenReturn(expected);
        AspectJProxyFactory factory = new AspectJProxyFactory(original);
        factory.setProxyTargetClass(true);
        factory.addAspect(new TikTokTaskRouter(tiktok,TikTokTestExecutors.direct()));
        DouyinVideoService proxy = factory.getProxy();
        assertSame(expected, proxy.crawlSingleAccount("emulator-5554", "same.user", "视频,评论", "地点"));
        verify(original).crawlSingleAccount("emulator-5554", "same.user", "视频,评论", "地点");
        VideoTags task = new VideoTags();
        proxy.asyncCrawlTask("emulator-5554", "same.user", task, "old-key", "old-token");
        verify(original).asyncCrawlTask("emulator-5554", "same.user", task, "old-key", "old-token");
        verifyNoInteractions(tiktok);
    }

    @Test void tiktokQueueUsesItsOwnWorkerAndNeverCallsDouyin() {
        DouyinVideoService original = mock(DouyinVideoService.class);
        TikTokTaskService tiktok = mock(TikTokTaskService.class);
        AspectJProxyFactory factory = new AspectJProxyFactory(original);
        factory.setProxyTargetClass(true);
        factory.addAspect(new TikTokTaskRouter(tiktok,TikTokTestExecutors.direct()));
        DouyinVideoService proxy = factory.getProxy();
        VideoTags task = new VideoTags();
        String serial = DeviceProfiles.tiktokSerial();
        proxy.asyncCrawlTask(serial, "same.user", task, "key", "token");
        verify(tiktok).execute(serial, "same.user", task, "key", "token");
        verifyNoInteractions(original);
    }

    @Test void taskNormalizationChangesOnlyTikTokRequests() {
        var router = new TikTokTaskRouter(mock(TikTokTaskService.class),TikTokTestExecutors.direct());
        VideoTags douyin = new VideoTags(); douyin.setDevId("emulator-5554"); douyin.setDouyinId("same.user");
        router.namespaceNewTask(douyin);
        assertEquals("same.user", douyin.getDouyinId());
        VideoTags tiktok = new VideoTags(); tiktok.setDevId(DeviceProfiles.tiktokSerial());
        tiktok.setDouyinId(" @Same.User,tiktok:same.user,another ");
        router.namespaceNewTask(tiktok);
        assertEquals("same.user,another", tiktok.getDouyinId());
    }

    @Test void rawIdentifiersStillRejectUnsafeInputs() {
        assertEquals("same.user", TikTokIdentity.accountKey("@Same.User"));
        assertEquals("1234567890123456789", TikTokIdentity.videoKey("1234567890123456789"));
        assertThrows(IllegalArgumentException.class, () -> TikTokIdentity.username("name;input tap 1 1"));
        assertThrows(IllegalArgumentException.class, () -> TikTokIdentity.videoKey("description-hash"));
    }

    @Test void staleDeviceRecordCannotSendTikTokEndpointIntoDouyin() {
        String serial = DeviceProfiles.tiktokSerial();
        try {
            DeviceProfiles.register(serial, DeviceProfiles.DOUYIN);
            assertEquals(DeviceProfiles.TIKTOK, DeviceProfiles.appPackage(serial));
            assertTrue(DeviceProfiles.isTikTok(serial));
        } finally { DeviceProfiles.register(serial, DeviceProfiles.TIKTOK); }
    }

    @Test void incompleteOrUnknownMediaCannotBeMarkedComplete() {
        Video video = new Video(); video.setUid("1234567890123456789");
        video.setJsonString("{\"comments_complete\":false,\"recording_complete\":false}");
        assertFalse(TikTokStorageService.complete(video, "视频,评论"));
        video.setVideoPath("/profile/tiktok/video.mp4");
        video.setJsonString("{\"comments_complete\":true,\"recording_complete\":true}");
        assertFalse(TikTokStorageService.complete(video, "视频,评论"), "没有真实录屏文件不能仅凭标记完成");
        assertTrue(TikTokStorageService.complete(video, "评论"));
    }

    @Test void workerReleasesLeaseAndPersistsFailureOnCollectionError() throws Exception {
        DeviceLeaseService leases = mock(DeviceLeaseService.class);
        IVideoTagsService tasks = mock(IVideoTagsService.class);
        IRunLogService logs = mock(IRunLogService.class);
        var worker = spy(new TikTokTaskService(leases, tasks, logs, mock(TikTokStorageService.class)));
        AutoCloseable renewal = mock(AutoCloseable.class);
        when(leases.keepAlive("key", "token")).thenReturn(renewal);
        doThrow(new IllegalStateException("TikTok ADB 设备离线")).when(worker).crawl(anyString(), anyString(), anyString());
        VideoTags task = new VideoTags(); task.setId(12L); task.setTags("基本信息");
        worker.execute(DeviceProfiles.tiktokSerial(), "some.user", task, "key", "token");
        assertEquals("3", task.getStatus());
        verify(renewal).close(); verify(leases).release("key", "token"); verify(tasks).updateVideoTags(task);
        verify(logs).insertRunLog(any());
    }

    @Test void incompleteSingleRunFinishesWithWarningsWithoutPausingOrRequeueing() throws Exception {
        DeviceLeaseService leases=mock(DeviceLeaseService.class);
        IVideoTagsService tasks=mock(IVideoTagsService.class);
        IRunLogService logs=mock(IRunLogService.class);
        var worker=spy(new TikTokTaskService(leases,tasks,logs,mock(TikTokStorageService.class)));
        when(leases.keepAlive("key","token")).thenReturn(()->{});
        doReturn(new TikTokCrawler.Result(List.of(Map.of("raw_id","1234567890123456789")),false,"本次未完整"))
                .when(worker).crawl(anyString(),anyString(),anyString());
        VideoTags task=new VideoTags(); task.setId(5558L); task.setTags("视频,评论,前六条"); task.setRunNum(1L);
        worker.execute(DeviceProfiles.tiktokSerial(),"yua_mikami",task,"key","token");
        assertEquals("2",task.getStatus()); assertEquals(1L,task.getRunNum());
        verify(logs).insertRunLog(argThat(log->log.getRuningDetail().contains("未核验全部数据完整")));
        verify(tasks).updateVideoTags(task); verify(leases).release("key","token");
    }

    @Test void anOrdinaryEscapedCollectionErrorDoesNotPauseTheTaskOrRetainItsDeviceLease() throws Exception {
        var leases=mock(DeviceLeaseService.class);var tasks=mock(IVideoTagsService.class);var logs=mock(IRunLogService.class);
        var worker=spy(new TikTokTaskService(leases,tasks,logs,mock(TikTokStorageService.class)));
        when(leases.keepAlive("key","token")).thenReturn(()->{});
        doThrow(new IllegalStateException("页面字段读取失败")).when(worker).crawl(anyString(),anyString(),anyString());
        var task=new VideoTags();task.setId(1L);task.setTags("视频,评论");
        worker.execute(DeviceProfiles.tiktokSerial(),"same.user",task,"key","token");
        assertEquals("2",task.getStatus());verify(leases).release("key","token");
        verify(tasks).updateVideoTags(task);
        verify(logs).insertRunLog(argThat(log->log.getRuningDetail().contains("部分步骤失败") && !log.getRuningDetail().contains("采集中断")));
    }

    @Test void transitionLogsAreSavedImmediatelyAndDoNotLeakToTheNextWorker() throws Exception {
        var leases=mock(DeviceLeaseService.class);var tasks=mock(IVideoTagsService.class);var logs=mock(IRunLogService.class);
        var worker=spy(new TikTokTaskService(leases,tasks,logs,mock(TikTokStorageService.class)));
        when(leases.keepAlive("key","token")).thenReturn(()->{});
        doAnswer(call->{
            TikTokProgress.report("ordinary progress");TikTokProgress.report("throttled progress");
            TikTokProgress.reportImportant("next video transition");
            return new TikTokCrawler.Result(List.of(),true,"done");
        }).when(worker).crawl(anyString(),anyString(),anyString());
        var task=new VideoTags();task.setId(5561L);task.setTags("评论");
        worker.execute(DeviceProfiles.tiktokSerial(),"kutarkelly",task,"key","token");
        TikTokProgress.reportImportant("outside task");
        verify(logs,times(3)).insertRunLog(any());
        verify(logs).insertRunLog(argThat(log->log.getRuningDetail().contains("next video transition")));
        verify(logs,never()).insertRunLog(argThat(log->log.getRuningDetail().contains("throttled progress") || log.getRuningDetail().contains("outside task")));
        assertEquals("2",task.getStatus());
    }
}
