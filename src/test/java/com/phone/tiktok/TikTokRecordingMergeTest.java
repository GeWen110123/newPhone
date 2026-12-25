package com.phone.adb;

import com.phone.common.config.RuoYiConfig;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import javax.imageio.ImageIO;
import java.awt.Color;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TikTokRecordingMergeTest {
    @TempDir Path directory;
    @Test void mixedAndroidAndPaddedClocksKeepTheirDurationAndTheLastSegmentPicture() throws Exception {
        Object previous=ReflectionTestUtils.getField(RuoYiConfig.class,"profile");ReflectionTestUtils.setField(RuoYiConfig.class,"profile",directory.toString());
        try {
            String ffmpeg=AndroidCollector.setting("FFMPEG_PATH",DouyinPathUtils.resolve("ffmpeg","bin","ffmpeg.exe"));
            assumeTrue(Files.isRegularFile(Path.of(ffmpeg)));Path first=directory.resolve("android.mp4"),second=directory.resolve("padded.mp4"),result=directory.resolve("merged.mp4");
            run(ffmpeg,"-y","-f","lavfi","-i","color=c=red:s=160x240:r=30","-t","30","-c:v","libx264","-video_track_timescale","90000",first.toString());
            run(ffmpeg,"-y","-f","lavfi","-i","color=c=blue:s=160x240:r=30","-t","2","-c:v","libx264","-video_track_timescale","15360",second.toString());
            TikTokRecordingMerge.merge(List.of(first,second),result,32);assertEquals(32,RecordingIntegrity.verify(result,32),.05);
            Path begin=directory.resolve("begin.png"),end=directory.resolve("end.png");
            run(ffmpeg,"-y","-ss","1","-i",result.toString(),"-frames:v","1",begin.toString());
            run(ffmpeg,"-y","-ss","31","-i",result.toString(),"-frames:v","1",end.toString());
            assertTrue(new Color(ImageIO.read(begin.toFile()).getRGB(80,120)).getRed()>200);
            assertTrue(new Color(ImageIO.read(end.toFile()).getRGB(80,120)).getBlue()>200);
        }finally{ReflectionTestUtils.setField(RuoYiConfig.class,"profile",previous);}
    }
    private void run(String... command) throws Exception {
        Process process=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("ffmpeg.log").toFile())).start();
        try{assertTrue(process.waitFor(30,TimeUnit.SECONDS));assertEquals(0,process.exitValue());}finally{if(process.isAlive())process.destroyForcibly();}
    }
}
