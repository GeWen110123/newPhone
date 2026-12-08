package com.phone.adb;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordingMotionTest {

    private static BufferedImage solid(int width, int height, int rgb) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, rgb);
            }
        }
        return image;
    }

    @Test
    void identicalFramesMeanFrozen() {
        assertFalse(RecordingMotion.framesDiffer(solid(120, 200, 0x336699), solid(120, 200, 0x336699)));
    }

    @Test
    void encoderNoiseIsNotMotion() {
        BufferedImage first = solid(120, 200, 0x336699);
        BufferedImage second = solid(120, 200, 0x336699);
        // 轻微压缩噪声（每通道 +4）不应被判成画面在动。
        for (int y = 0; y < 200; y++) {
            second.setRGB(10, y, 0x376A9D);
        }
        assertFalse(RecordingMotion.framesDiffer(first, second));
    }

    @Test
    void overlayAnimationIsNotMotion() {
        // 实测暂停画面里约 1% 像素在动（覆盖层动画 + 编码噪声），不能被判成播放。
        BufferedImage first = solid(400, 800, 0x203040);
        BufferedImage second = solid(400, 800, 0x203040);
        for (int y = 0; y < 40; y++) {
            for (int x = 0; x < 40; x++) {
                second.setRGB(x, y, 0xF0F0F0);
            }
        }
        assertFalse(RecordingMotion.framesDiffer(first, second));
    }

    @Test
    void changedFramesMeanPlaying() {
        BufferedImage first = solid(120, 200, 0x102030);
        BufferedImage second = solid(120, 200, 0x102030);
        for (int y = 40; y < 160; y++) {
            for (int x = 20; x < 100; x++) {
                second.setRGB(x, y, 0xE0D0C0);
            }
        }
        assertTrue(RecordingMotion.framesDiffer(first, second));
    }

    @Test
    void nullFrameIsTreatedAsMotion() {
        assertTrue(RecordingMotion.framesDiffer(null, solid(10, 10, 0)));
    }

    @Test
    void missingRecordingIsNotFrozen() {
        assertFalse(RecordingMotion.isFrozen(java.nio.file.Path.of("C:/temp/not-exists-recording.mp4"), 12));
    }
}
