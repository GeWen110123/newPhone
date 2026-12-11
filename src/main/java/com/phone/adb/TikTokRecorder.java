package com.phone.adb;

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
        var prepared=new TikTokPlayback.Prepared(initial.durationSeconds(),false,false,false);
        if(prepared.durationSeconds()<=0 && !photo) {
            try {prepared=new TikTokPlayback(device).prepare();}
            catch(Exception error) {
                if(error instanceof InterruptedException || Thread.currentThread().isInterrupted())throw error;
                device.releaseSeek();
                requirePlayer(new TikTokUi(device.source()));
                metadata.put("duration_read_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));
            }
        }
        if(prepared.held())device.releaseSeek();
        int duration=prepared.durationSeconds();
        boolean known = duration > 0;
        int seconds = known ? duration : 15;
        if(photo)metadata.put("media_type","photo");
        metadata.put("duration_known", known);
        metadata.put("recording_target_seconds", seconds);
        metadata.put("page_duration_seconds",known?duration:-1);
        metadata.put("recording_start_buffer_seconds",0);
        metadata.put("recording_capture_mode","timed");
        metadata.put("recording_policy", known ? "tiktok_page_duration" : "tiktok_15_second_fallback");
        metadata.put("recording_truncated", false);
        metadata.put("recording_seek_start_confirmed",prepared.fromStart());
        metadata.put("recording_from_start_confirmed",false);
        Path directory=TikTokPaths.videoDirectory(output,metadata.get("author").toString());
        String stamp = String.format("video_%03d_%d",((Number)metadata.get("video_index")).intValue(),System.currentTimeMillis());
        List<Path> parts = new ArrayList<>();
        double rawSeconds=0;
        boolean padded=false;
        for (int offset = 0, part = 0; offset < seconds; offset += 30, part++) {
            int length = Math.min(30, seconds - offset);
            Path file = directory.resolve(stamp + String.format("_part%02d.mp4",part+1));
            requirePlayer(new TikTokUi(device.source()));
            recorder.recordSegment(serial, length, file);
            double raw=RecordingIntegrity.verify(file,0);
            rawSeconds+=raw;
            if(!RecordingIntegrity.hasSufficientDuration(raw,length)) {
                normalizeDuration(file,length);
                padded=true;
            }
            RecordingIntegrity.verify(file,length);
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
        metadata.put("recording_raw_duration_seconds",rawSeconds);
        metadata.put("recording_static_tail_padded",padded);
        metadata.put("recording_motion_verified", false);
        metadata.put("recording_motion_check","disabled");
        metadata.put("recording_complete", true);
        metadata.put("video_path", DouyinPathUtils.webPath(result.toString()));
        System.out.printf("[tiktok-recording] id=%s target=%d actual=%.3f pageDuration=%d durationKnown=%s motionCheck=disabled file=%s%n", id, seconds,actual,duration,known,result);
        TikTokProgress.reportImportant((photo?"图片作品 ":"视频 ") + id + "：录屏文件实测 " + String.format(Locale.ROOT,"%.3f",actual) + " 秒，录制目标="+seconds+" 秒，页面总时长="+(known?duration+" 秒":"未获取，使用15秒兜底")+"，不检查播放状态");
    }

    private void requirePlayer(TikTokUi ui) {
        if(!DeviceProfiles.appPackage(serial).equals(device.currentPackage()) || !ui.videoPage())
            throw new IllegalStateException("当前不是 TikTok 作品播放页，停止录屏");
    }

    /** Android may stop emitting frames on a static screen; retain its last frame to the timed end. */
    private void normalizeDuration(Path file,int seconds) throws Exception {
        Path normalized=file.resolveSibling(file.getFileName()+".timed.mp4");
        String ffmpeg=AndroidCollector.setting("FFMPEG_PATH",DouyinPathUtils.resolve("ffmpeg","bin","ffmpeg.exe"));
        Process process=new ProcessBuilder(ffmpeg,"-y","-i",file.toString(),"-an","-vf",
                "tpad=stop_mode=clone:stop_duration="+seconds+",trim=duration="+seconds+",setpts=PTS-STARTPTS",
                "-r","30","-c:v","libx264","-preset","veryfast","-crf","18","-pix_fmt","yuv420p",
                "-movflags","+faststart",normalized.toString()).redirectErrorStream(true)
                .redirectOutput(Path.of(file+".timed.log").toFile()).start();
        try {
            if(!process.waitFor(120,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IllegalStateException("TikTok 录屏补齐目标时长失败: "+seconds+" 秒");
            RecordingIntegrity.verify(normalized,seconds);
            Files.move(normalized,file,StandardCopyOption.REPLACE_EXISTING);
        } finally {if(process.isAlive())process.destroyForcibly();}
    }

}
