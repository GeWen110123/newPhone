package com.phone.adb;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 画面运动检测：用"两帧是否一致"判断视频到底有没有在播放。
 *
 * <p>抖音暂停时画面中央只叠一个半透明的 ▶ 覆盖层（控件栏收起），这个覆盖层不在无障碍层级里，
 * 所以按 content-desc 找"播放视频"按钮永远找不到，会误判成"正在播放"，录出来一整段静止画面。
 * 这里改成直接比像素：暂停 = 两帧完全一致。</p>
 */
final class RecordingMotion {
    /** 单通道差值阈值，低于该值的差异当作编码噪声。 */
    private static final int PIXEL_DELTA = 12;
    /**
     * 变化像素占比超过该值才算画面在动。
     *
     * <p>实测：暂停画面（含覆盖层动画 + h264 编码噪声）变化像素约 1%，正常播放约 64%，
     * 所以 3% 是两者的安全分界。</p>
     */
    private static final double MOVING_RATIO = 0.03;

    private RecordingMotion() {
    }

    /** 两帧是否明显不同（采样步长 2，忽略亚像素噪声）。 */
    static boolean framesDiffer(BufferedImage first, BufferedImage second) {
        if (first == null || second == null) return true;
        int width = Math.min(first.getWidth(), second.getWidth());
        int height = Math.min(first.getHeight(), second.getHeight());
        if (width <= 0 || height <= 0) return true;
        long changed = 0;
        long total = 0;
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                int a = first.getRGB(x, y);
                int b = second.getRGB(x, y);
                total++;
                int delta = Math.max(channelDelta(a, b, 16), Math.max(channelDelta(a, b, 8), channelDelta(a, b, 0)));
                if (delta > PIXEL_DELTA) changed++;
            }
        }
        return total > 0 && changed > total * MOVING_RATIO;
    }

    private static int channelDelta(int a, int b, int shift) {
        return Math.abs(((a >> shift) & 0xFF) - ((b >> shift) & 0xFF));
    }

    /**
     * 录屏文件是不是"静止画面"。
     *
     * <p>取时长 25% 与 75% 两帧比对；两帧一致说明录的时候视频根本没在播。
     * 抽帧失败时返回 false（不误判），交由时长校验兜底。</p>
     */
    static boolean isFrozen(Path recording, double durationSeconds) {
        if (recording == null || !Files.isRegularFile(recording)) return false;
        double span = durationSeconds > 0 ? durationSeconds : 10;
        double first = Math.max(0.4, span * 0.25);
        double second = Math.max(first + 0.8, span * 0.75);
        try {
            BufferedImage a = grabFrame(recording, first);
            BufferedImage b = grabFrame(recording, second);
            if (a == null || b == null) return false;
            return !framesDiffer(a, b);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static BufferedImage grabFrame(Path recording, double seconds) throws IOException, InterruptedException {
        Path frame = Files.createTempFile("rec-frame-", ".png");
        try {
            Process ffmpeg = new ProcessBuilder(ffmpegPath(), "-y", "-loglevel", "error",
                    "-ss", String.format(Locale.ROOT, "%.2f", seconds),
                    "-i", recording.toString(), "-frames:v", "1", frame.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (!ffmpeg.waitFor(20, TimeUnit.SECONDS)) return null;
                if (ffmpeg.exitValue() != 0) return null;
            } finally {
                if (ffmpeg.isAlive()) ffmpeg.destroyForcibly();
            }
            if (!Files.isRegularFile(frame) || Files.size(frame) == 0) return null;
            return ImageIO.read(frame.toFile());
        } finally {
            Files.deleteIfExists(frame);
        }
    }

    private static String ffmpegPath() {
        String configured = AndroidCollector.setting("FFMPEG_PATH", null);
        if (configured != null) return configured;
        return DouyinPathUtils.resolve("ffmpeg", "bin", "ffmpeg.exe");
    }
}
