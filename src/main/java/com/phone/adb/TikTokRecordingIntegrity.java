package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.module.domain.Video;
import java.nio.file.*;

/** Completion requires the actual transferred recording, not just a metadata flag. */
public final class TikTokRecordingIntegrity {
    private TikTokRecordingIntegrity() { }
    public static boolean complete(Video video) {
        try {
            var info = JSON.parseObject(video.getJsonString());
            if (info == null || !info.getBooleanValue("recording_complete") || video.getVideoPath() == null) return false;
            int seconds = info.containsKey("recording_target_seconds")?info.getIntValue("recording_target_seconds"):info.getIntValue("recording_duration_seconds");
            if (seconds <= 0) return false;
            Path root = Path.of(DouyinPathUtils.root()).toAbsolutePath().normalize();
            String web = video.getVideoPath();
            Path file = web.startsWith("/profile/") ? root.resolve(web.substring(9)).normalize() : Path.of(web).toAbsolutePath().normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) return false;
            RecordingIntegrity.verify(file, seconds);
            return true;
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); return false; }
        catch (Exception error) { return false; }
    }
}
