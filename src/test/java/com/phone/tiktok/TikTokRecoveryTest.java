package com.phone.adb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokRecoveryTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings={"未确认 TikTok 作品的发布者和链接","FFmpeg 合并失败","数据库临时不可用",
            "截图文件写入失败","Connect timed out","等待评论入口超时"})
    void ordinaryErrorsAreRecordedAndTheFollowingStepStillRuns(String message) throws Exception {
        var device=mock(TikTokDevice.class);when(device.width()).thenReturn(900);when(device.height()).thenReturn(1600);
        when(device.currentPackage()).thenReturn(DeviceProfiles.TIKTOK);
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            Map<String,Object> result=new LinkedHashMap<>();
            assertFalse(crawler.runStep(result,"当前步骤",()->{throw new IllegalStateException(message);}));
            assertTrue(crawler.runStep(result,"下一步骤",()->result.put("next_step",true)));
            assertEquals(true,result.get("next_step"));assertEquals(true,result.get("collection_has_errors"));
            assertEquals(message,((Map<?,?>)result.get("collection_errors")).get("当前步骤"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"ADB 操作失败: device offline","ADB 操作失败: device '192.168.0.27:5555' not found",
            "TikTok ADB 页面读取失败","模拟器异常，无法读取当前应用"})
    void actualEmulatorAndAdbFailuresStillStopTheCurrentFlow(String message) throws Exception {
        var device=mock(TikTokDevice.class);when(device.width()).thenReturn(900);when(device.height()).thenReturn(1600);
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            Map<String,Object> result=new LinkedHashMap<>();
            assertThrows(IllegalStateException.class,()->crawler.runStep(result,"设备操作",()->{throw new IllegalStateException(message);}));
            assertFalse(result.containsKey("collection_errors"));
        }
    }

    @Test void aFailedDeviceProbeMakesAnOtherwiseOrdinaryErrorFatal() throws Exception {
        var device=mock(TikTokDevice.class);when(device.width()).thenReturn(900);when(device.height()).thenReturn(1600);
        when(device.currentPackage()).thenThrow(new IllegalStateException("transport unavailable"));
        try(var crawler=new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory)) {
            var error=assertThrows(IllegalStateException.class,()->crawler.runStep(new LinkedHashMap<>(),"读取链接",()->{throw new IllegalStateException("invalid link");}));
            assertTrue(error.getMessage().contains("模拟器异常"));
        }
    }

    @Test void manualCancellationIsNeverConvertedToAnOrdinaryWarning() {
        assertTrue(TikTokCollectionRecovery.mustStop(new InterruptedException()));
        assertTrue(TikTokCollectionRecovery.mustStop(new RuntimeException(new CancellationException())));
        assertFalse(TikTokCollectionRecovery.mustStop(new IllegalStateException("普通错误")));
    }

    @Test void profileReadFailureStillProvidesTheTaskAccountForTheFollowingVideoSteps() throws Exception {
        var device=mock(TikTokDevice.class);when(device.width()).thenReturn(900);when(device.height()).thenReturn(1600);
        when(device.currentPackage()).thenReturn(DeviceProfiles.TIKTOK);
        try(var crawler=spy(new TikTokCrawler(device,DeviceProfiles.tiktokSerial(),directory))) {
            doThrow(new IllegalStateException("昵称字段不存在")).when(crawler).account("same.user");
            var profile=crawler.accountOrFallback("same.user");
            assertEquals("same.user",profile.get("id"));assertEquals("-1",profile.get("works_count"));
            assertEquals(true,profile.get("collection_has_errors"));
        }
    }

    @Test void localCaptureIdsHaveTheirOwnNamespaceAndDoNotPretendToBePlatformIds() {
        String first=TikTokIdentity.localVideoId(),second=TikTokIdentity.localVideoId();
        assertNotEquals(first,second);assertTrue(first.matches("local-[a-f0-9]{32}"));
        assertEquals("tiktok:"+first,TikTokIdentity.videoKey(first));
        assertThrows(IllegalArgumentException.class,()->TikTokIdentity.videoKey("local-../../escape"));
    }
}
