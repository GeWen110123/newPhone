package com.phone.adb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

final class RecordingIntegrity {
    private RecordingIntegrity() {}

    static double verify(Path recording, int expectedSeconds) throws IOException, InterruptedException {
        String ffprobe = AndroidCollector.setting("FFPROBE_PATH", DouyinPathUtils.resolve("ffmpeg", "bin", "ffprobe.exe"));
        Process probe = new ProcessBuilder(ffprobe, "-v", "error", "-select_streams", "v:0",
                "-show_entries", "stream=duration", "-of", "default=noprint_wrappers=1:nokey=1",
                recording.toString()).redirectErrorStream(true).start();
        try {
            if (!probe.waitFor(15, TimeUnit.SECONDS)) throw new IOException("录屏时长校验超时: " + recording);
            String output = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (probe.exitValue() != 0) throw new IOException("录屏无法读取: " + recording + " " + output);
            double duration;
            try {
                duration = Double.parseDouble(output);
            } catch (NumberFormatException e) {
                throw new IOException("录屏缺少可读取的视频时长: " + recording, e);
            }
            if (!hasSufficientDuration(duration, expectedSeconds)) {
                throw new IOException("录屏实际时长 " + duration + " 秒，小于目标 " + expectedSeconds + " 秒: " + recording);
            }
            return duration;
        } finally {
            if (probe.isAlive()) probe.destroyForcibly();
        }
    }

    static boolean hasSufficientDuration(double actualSeconds, int expectedSeconds) {
        double tolerance = Math.min(1.5, expectedSeconds * 0.10);
        return Double.isFinite(actualSeconds) && actualSeconds > 0 && actualSeconds >= expectedSeconds - tolerance;
    }
}
