package com.phone.adb;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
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

    @Test void staticPhotoProducesARealFifteenSecondFileWithoutTappingOrMotionChecks() throws Exception {
        String ffmpeg=AndroidCollector.setting("FFMPEG_PATH",DouyinPathUtils.resolve("ffmpeg","bin","ffmpeg.exe"));
        assumeTrue(Files.isRegularFile(Path.of(ffmpeg)),"FFmpeg required for media integration test");
        Path shortFile=directory.resolve("static-source.mp4");
        var process=new ProcessBuilder(ffmpeg,"-y","-f","lavfi","-i","color=c=blue:s=160x240:r=30","-t","2",
                "-c:v","libx264","-pix_fmt","yuv420p",shortFile.toString()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("fixture.log").toFile()).start();
        try {assertTrue(process.waitFor(30,TimeUnit.SECONDS));assertEquals(0,process.exitValue());}
        finally{if(process.isAlive())process.destroyForcibly();}
        var device=device("<hierarchy>"+PLAYER+"<n resource-id='app:id/s6a' text='Photo'/></hierarchy>");
        var recorder=mock(AdbVideoRecorder.class);
        doAnswer(call->{Files.copy(shortFile,call.getArgument(2,Path.class));return null;})
                .when(recorder).recordSegment(eq(DeviceProfiles.tiktokSerial()),eq(15),any(Path.class));
        var metadata=metadata();
        new TikTokRecorder(device,DeviceProfiles.tiktokSerial(),directory,recorder).record(metadata,"1234567890123456789");
        verify(recorder,times(1)).recordSegment(eq(DeviceProfiles.tiktokSerial()),eq(15),any(Path.class));
        verify(device,never()).shell(any(String[].class));verify(device,never()).screenshot();verify(device,never()).holdSeekStart();
        assertEquals("photo",metadata.get("media_type"));assertEquals("tiktok_photo_15_seconds",metadata.get("recording_policy"));
        assertEquals(15,metadata.get("recording_target_seconds"));assertEquals(true,metadata.get("recording_complete"));
        assertEquals(false,metadata.get("recording_motion_verified"));assertEquals(true,metadata.get("recording_static_tail_padded"));
        assertEquals(2,((Number)metadata.get("recording_raw_duration_seconds")).doubleValue(),.05);
        assertEquals(15,((Number)metadata.get("recording_actual_seconds")).doubleValue(),.05);
        try(var files=Files.walk(directory.resolve("video"))) {
            Path result=files.filter(p->p.toString().endsWith(".mp4")).findFirst().orElseThrow();
            assertEquals(15,RecordingIntegrity.verify(result,15),.05);
        }
    }

    private static TikTokUi ui(String body){return new TikTokUi("<hierarchy>"+body+"</hierarchy>");}
    private static TikTokDevice device(String xml){var device=mock(TikTokDevice.class);when(device.source()).thenReturn(xml);when(device.currentPackage()).thenReturn(DeviceProfiles.TIKTOK);return device;}
    private static Map<String,Object> metadata(){var info=new LinkedHashMap<String,Object>();info.put("author","photo.test");info.put("video_index",1);return info;}
}
