package com.phone.adb;

import org.w3c.dom.Element;
import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/** TikTok-only recording policy matching Douyin: 30s chunks, 20Mbps ADB transport, 30s fallback. */
final class TikTokRecorder {
    private final TikTokDevice device;
    private final String serial;
    private final Path output;
    TikTokRecorder(TikTokDevice device, String serial, Path output) { this.device = device; this.serial = serial; this.output = output; }

    void record(Map<String, Object> metadata, String id) throws Exception {
        TikTokUi ui = new TikTokUi(device.source());
        int duration = ui.durationSeconds();
        if (duration <= 0) {
            tap(device.width() / 2, device.height() / 2);
            Thread.sleep(400); ui = new TikTokUi(device.source()); duration = ui.durationSeconds();
        }
        Optional<Element> seek = ui.nodes().stream().filter(n -> n.getAttribute("class").contains("SeekBar")
                && bounds(n)[1] > device.height() / 2).findFirst();
        if (seek.isPresent()) {
            int[] b = bounds(seek.get());
            tap(b[0] + 2, (b[1] + b[3]) / 2);
        }
        boolean known = duration > 0;
        int seconds = known ? Math.min(900, duration) : 30;
        metadata.put("duration_known", known);
        metadata.put("recording_duration_seconds", seconds);
        metadata.put("recording_policy", known ? "page_duration" : "douyin_30_second_fallback");
        metadata.put("recording_truncated", known && duration > 900);
        metadata.put("recording_from_start_confirmed", seek.isPresent());
        Path directory=TikTokPaths.videoDirectory(output,metadata.get("author").toString());
        String stamp = String.format("video_%03d_%d",((Number)metadata.get("video_index")).intValue(),System.currentTimeMillis());
        var recorder = new AdbVideoRecorder(AndroidCollector.current().adbPrefix(), 15, 45);
        List<Path> parts = new ArrayList<>();
        for (int offset = 0, part = 0; offset < seconds; offset += 30, part++) {
            int length = Math.min(30, seconds - offset);
            Path file = directory.resolve(stamp + String.format("_part%02d.mp4",part+1));
            for (int retry = 0; ; retry++) {
                ensurePlaying();
                recorder.recordSegment(serial, length, file);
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
        RecordingIntegrity.verify(result, seconds);
        metadata.put("recording_motion_verified", true);
        metadata.put("recording_complete", true);
        metadata.put("video_path", DouyinPathUtils.webPath(result.toString()));
        System.out.printf("[tiktok-recording] id=%s seconds=%d durationKnown=%s motionVerified=true file=%s%n", id, seconds, known, result);
        TikTokProgress.report("视频 " + id + "：录屏已保存 " + seconds + " 秒，时长来源=" + (known ? "页面" : "抖音同口径30秒兜底") + "，动态画面校验通过");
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
    private static int[] bounds(Element n) {
        Matcher m = Pattern.compile("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]").matcher(n.getAttribute("bounds"));
        return m.matches() ? new int[]{Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2)),Integer.parseInt(m.group(3)),Integer.parseInt(m.group(4))} : new int[4];
    }
}
