package com.phone.adb;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** TikTok timeline capture: 30s chunks, 20Mbps ADB transport, measured file duration. */
final class TikTokRecorder {
    private final TikTokDevice device;
    private final String serial;
    private final Path output;
    private final AdbVideoRecorder recorder;
    TikTokRecorder(TikTokDevice device, String serial, Path output) {
        this(device,serial,output,new AdbVideoRecorder(AndroidCollector.current().adbPrefix(),15,45));
    }
    TikTokRecorder(TikTokDevice device, String serial, Path output, AdbVideoRecorder recorder) {
        this.device = device; this.serial = serial; this.output = output; this.recorder=recorder;
    }

    void record(Map<String, Object> metadata, String id) throws Exception {
        TikTokUi initial=new TikTokUi(device.source());
        requirePlayer(initial);
        boolean photo="photo".equals(metadata.get("media_type")) || initial.photoPost();
        var prepared=photo ? new TikTokPlayback.Prepared(-1,false,false,false) : new TikTokPlayback(device).prepare();
        if(prepared.held())device.releaseSeek();
        int duration=prepared.durationSeconds();
        boolean known = duration > 0;
        int buffer=known?1:0;
        int seconds = photo ? 15 : known ? Math.min(900, duration+buffer) : 30;
        if(photo)metadata.put("media_type","photo");
        metadata.put("duration_known", known);
        metadata.put("recording_target_seconds", seconds);
        metadata.put("page_duration_seconds",known?duration:-1);
        metadata.put("recording_start_buffer_seconds",buffer);
        metadata.put("recording_capture_mode",photo?"photo":"full_loop");
        metadata.put("recording_policy", photo ? "tiktok_photo_15_seconds" : known ? "tiktok_timeline_with_start_buffer" : "douyin_30_second_fallback");
        metadata.put("recording_truncated", known && duration+buffer > 900);
        metadata.put("recording_seek_start_confirmed",prepared.fromStart());
        metadata.put("recording_from_start_confirmed",false);
        Path directory=TikTokPaths.videoDirectory(output,metadata.get("author").toString());
        String stamp = String.format("video_%03d_%d",((Number)metadata.get("video_index")).intValue(),System.currentTimeMillis());
        List<Path> parts = new ArrayList<>();
        for (int offset = 0, part = 0; offset < seconds; offset += 30, part++) {
            int length = Math.min(30, seconds - offset);
            Path file = directory.resolve(stamp + String.format("_part%02d.mp4",part+1));
            for (int retry = 0; ; retry++) {
                if(photo) requirePlayer(new TikTokUi(device.source())); else ensurePlaying();
                recorder.recordSegment(serial, length, file);
                if(photo) {
                    requirePlayer(new TikTokUi(device.source()));
                    normalizePhotoDuration(file,metadata);
                    break;
                }
                RecordingIntegrity.verify(file, length);
                if (!RecordingMotion.isFrozen(file, length)) break;
                if (retry >= 2) throw new IllegalStateException("TikTok 录屏持续为静止画面，未标记完成: " + id);
            }
            parts.add(file);
        }
        Path result = parts.get(0);
        if (parts.size() > 1) {
            Path list = directory.resolve(stamp + "_segments.txt");
            Files.write(list, parts.stream().map(p -> "file '" + p.getFileName() + "'").toList());
            result = directory.resolve(stamp + ".mp4");
            String ffmpeg = AndroidCollector.setting("FFMPEG_PATH", DouyinPathUtils.resolve("ffmpeg", "bin", "ffmpeg.exe"));
            Process process = new ProcessBuilder(ffmpeg, "-y", "-f", "concat", "-safe", "0", "-i", list.toString(), "-c", "copy", result.toString())
                    .redirectErrorStream(true).redirectOutput(directory.resolve(stamp + "_merge.log").toFile()).start();
            try {
                if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IllegalStateException("TikTok 录屏合并失败");
            } finally { if (process.isAlive()) process.destroyForcibly(); }
        }
        double actual=RecordingIntegrity.verify(result, seconds);
        metadata.put("recording_duration_seconds",actual);
        metadata.put("recording_actual_seconds",actual);
        metadata.put("recording_motion_verified", !photo);
        metadata.put("recording_motion_check",photo?"not_applicable_photo":"passed");
        metadata.put("recording_complete", true);
        metadata.put("video_path", DouyinPathUtils.webPath(result.toString()));
        System.out.printf("[tiktok-recording] id=%s target=%d actual=%.3f pageDuration=%d durationKnown=%s motionVerified=%s file=%s%n", id, seconds,actual,duration,known,!photo,result);
        TikTokProgress.reportImportant((photo?"图片作品 ":"视频 ") + id + "：录屏文件实测 " + String.format(Locale.ROOT,"%.3f",actual) + " 秒，录制目标="+seconds+" 秒，"+(photo?"图片作品固定15秒，允许静止画面":"页面总时长="+(known?duration+" 秒":"未显示，使用30秒兜底")+"，动态画面校验通过"));
    }

    private void requirePlayer(TikTokUi ui) {
        if(!DeviceProfiles.appPackage(serial).equals(device.currentPackage()) || !ui.videoPage())
            throw new IllegalStateException("当前不是 TikTok 作品播放页，停止录屏");
    }

    /** Android's encoder may emit no frames after a still image; preserve that final frame until 15s. */
    private void normalizePhotoDuration(Path file,Map<String,Object> metadata) throws Exception {
        double raw=RecordingIntegrity.verify(file,0);
        metadata.put("recording_raw_duration_seconds",raw);
        boolean pad=raw<15;
        metadata.put("recording_static_tail_padded",pad);
        if(!pad)return;
        Path normalized=file.resolveSibling(file.getFileName()+".photo.mp4");
        String ffmpeg=AndroidCollector.setting("FFMPEG_PATH",DouyinPathUtils.resolve("ffmpeg","bin","ffmpeg.exe"));
        Process process=new ProcessBuilder(ffmpeg,"-y","-i",file.toString(),"-an","-vf",
                "tpad=stop_mode=clone:stop_duration=15,trim=duration=15,setpts=PTS-STARTPTS",
                "-r","30","-c:v","libx264","-preset","veryfast","-crf","18","-pix_fmt","yuv420p",
                "-movflags","+faststart",normalized.toString()).redirectErrorStream(true)
                .redirectOutput(Path.of(file+".photo.log").toFile()).start();
        try {
            if(!process.waitFor(120,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IllegalStateException("TikTok 图片录屏补齐15秒失败");
            RecordingIntegrity.verify(normalized,15);
            Files.move(normalized,file,StandardCopyOption.REPLACE_EXISTING);
        } finally {if(process.isAlive())process.destroyForcibly();}
    }

    private void ensurePlaying() throws Exception {
        for (int attempt = 0; attempt < 6; attempt++) {
            if (!DeviceProfiles.appPackage(serial).equals(device.currentPackage())) throw new IllegalStateException("录屏时已离开 TikTok");
            BufferedImage first = frame(); Thread.sleep(450); BufferedImage second = frame();
            if (RecordingMotion.framesDiffer(first, second)) return;
            if (attempt % 2 == 1) tap(device.width() / 2, device.height() / 2);
            Thread.sleep(500);
        }
        throw new IllegalStateException("TikTok 播放画面未就绪，停止录屏");
    }
    private BufferedImage frame() throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(device.screenshot()));
        if (image == null) throw new IllegalStateException("无法读取 TikTok 播放截图");
        int top = image.getHeight() / 10, height = image.getHeight() * 56 / 100;
        return image.getSubimage(0, top, image.getWidth(), Math.min(height, image.getHeight() - top));
    }
    private void tap(int x, int y) { device.shell("input", "tap", "" + x, "" + y); }
}
