package com.phone.adb;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.phone.common.config.RuoYiConfig;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class TikTokPhotoRecordingTest {
    @TempDir Path directory;
    static final String PLAYER="<n resource-id='app:id/cn1' text='0'/>";
    Object previousProfile;
    @BeforeEach void configureOutput(){previousProfile=ReflectionTestUtils.getField(RuoYiConfig.class,"profile");ReflectionTestUtils.setField(RuoYiConfig.class,"profile",directory.toString());}
    @AfterEach void restoreOutput(){ReflectionTestUtils.setField(RuoYiConfig.class,"profile",previousProfile);}

    @Test void recognizesPhotoLinksAndDedicatedPhotoMarkers() {
        assertTrue(ui(PLAYER+"<n text='https://www.tiktok.com/@u/photo/1234567890123456789'/>").photoPost());
        assertTrue(ui(PLAYER+"<n resource-id='app:id/s6a' text='Photo'/>").photoPost());
        assertTrue(ui(PLAYER+"<n resource-id='app:id/photo_indicator' text='图片'/>").photoPost());
    }

    @Test void captionsAndSharePanelsDoNotBecomePhotoPlayers() {
        assertFalse(ui(PLAYER+"<n resource-id='app:id/desc' text='Photo'/>").photoPost());
        assertFalse(ui(PLAYER+"<n resource-id='app:id/s6a' text='Photo'/><n text='Send to'/>").photoPost());
        assertFalse(ui("<n resource-id='app:id/s6a' text='Photo'/>").photoPost());
        assertFalse(ui(PLAYER+"<n text='https://www.tiktok.com/@u/video/1234567890123456789'/>").photoPost());
    }

    @Test void photoMetadataCannotBypassThePlayerGuard() {
        var device=device("<hierarchy><n text='Send to'/></hierarchy>");
        var recorder=mock(AdbVideoRecorder.class);
        var metadata=metadata();metadata.put("media_type","photo");
        assertThrows(IllegalStateException.class,()->new TikTokRecorder(device,DeviceProfiles.tiktokSerial(),directory,recorder).record(metadata,"1234567890123456789"));
        verifyNoInteractions(recorder);
        assertFalse(metadata.containsKey("recording_complete"));
    }

    @ParameterizedTest
    @ValueSource(strings={"photo","unknown","read_error","known","multiple_segments"})
    void staticScreenUsesPageDurationOrFifteenSecondsWithoutMotionChecks(String scenario) throws Exception {
        String ffmpeg=AndroidCollector.setting("FFMPEG_PATH",DouyinPathUtils.resolve("ffmpeg","bin","ffmpeg.exe"));
        assumeTrue(Files.isRegularFile(Path.of(ffmpeg)),"FFmpeg required for media integration test");
        Path shortFile=directory.resolve("static-source.mp4");
        var process=new ProcessBuilder(ffmpeg,"-y","-f","lavfi","-i","color=c=blue:s=160x240:r=30","-t","2",
                "-c:v","libx264","-pix_fmt","yuv420p",shortFile.toString()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("fixture.log").toFile()).start();
        try {assertTrue(process.waitFor(30,TimeUnit.SECONDS));assertEquals(0,process.exitValue());}
        finally{if(process.isAlive())process.destroyForcibly();}
        boolean known=scenario.equals("known") || scenario.equals("multiple_segments");
        int seconds=scenario.equals("multiple_segments")?32:known?12:15;
        String body=scenario.equals("photo")?"<n resource-id='app:id/s6a' text='Photo'/>"
                :known?"<n resource-id='app:id/r70' text='00:"+seconds+"'/>"
                :"<n class='android.widget.SeekBar' bounds='[20,1800][1060,1850]'/>";
        String xml="<hierarchy>"+PLAYER+body+"</hierarchy>";
        var device=device(xml);when(device.height()).thenReturn(1920);
        if(scenario.equals("unknown"))when(device.holdSeekStart()).thenReturn(xml);
        if(scenario.equals("read_error"))when(device.holdSeekStart()).thenThrow(new IllegalStateException("Timeline unavailable"));
        var recorder=mock(AdbVideoRecorder.class);
        doAnswer(call->{Files.copy(shortFile,call.getArgument(2,Path.class));return null;})
                .when(recorder).recordSegment(eq(DeviceProfiles.tiktokSerial()),anyInt(),any(Path.class));
        var metadata=metadata();
        new TikTokRecorder(device,DeviceProfiles.tiktokSerial(),directory,recorder).record(metadata,"1234567890123456789");
        if(seconds>30) {
            verify(recorder).recordSegment(eq(DeviceProfiles.tiktokSerial()),eq(30),any(Path.class));
            verify(recorder).recordSegment(eq(DeviceProfiles.tiktokSerial()),eq(2),any(Path.class));
        }else verify(recorder).recordSegment(eq(DeviceProfiles.tiktokSerial()),eq(seconds),any(Path.class));
        verifyNoMoreInteractions(recorder);
        verify(device,never()).shell(any(String[].class));verify(device,never()).screenshot();
        if(scenario.equals("photo"))assertEquals("photo",metadata.get("media_type"));
        assertEquals(known?"tiktok_page_duration":"tiktok_15_second_fallback",metadata.get("recording_policy"));
        assertEquals(seconds,metadata.get("recording_target_seconds"));assertEquals(true,metadata.get("recording_complete"));
        assertEquals(known?seconds:-1,metadata.get("page_duration_seconds"));
        assertEquals(0,metadata.get("recording_start_buffer_seconds"));assertEquals("disabled",metadata.get("recording_motion_check"));
        assertEquals(false,metadata.get("recording_motion_verified"));assertEquals(true,metadata.get("recording_static_tail_padded"));
        assertEquals(seconds>30?4:2,((Number)metadata.get("recording_raw_duration_seconds")).doubleValue(),.05);
        assertEquals(seconds,((Number)metadata.get("recording_actual_seconds")).doubleValue(),.05);
        Path result=directory.resolve(metadata.get("video_path").toString().substring(9));
        assertEquals(seconds,RecordingIntegrity.verify(result,seconds),.05);
    }

    private static TikTokUi ui(String body){return new TikTokUi("<hierarchy>"+body+"</hierarchy>");}
    private static TikTokDevice device(String xml){var device=mock(TikTokDevice.class);when(device.source()).thenReturn(xml);when(device.currentPackage()).thenReturn(DeviceProfiles.TIKTOK);return device;}
    private static Map<String,Object> metadata(){var info=new LinkedHashMap<String,Object>();info.put("author","photo.test");info.put("video_index",1);return info;}
}
