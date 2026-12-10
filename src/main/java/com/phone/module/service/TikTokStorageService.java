package com.phone.module.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.adb.TikTokIdentity;
import com.phone.adb.TikTokRecordingIntegrity;
import com.phone.module.domain.Account;
import com.phone.module.domain.Video;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** 沿用账号/视频/评论业务表，所有关联 ID 加 tiktok: 前缀。 */
@Service
public class TikTokStorageService {
    private final IAccountService accounts;
    private final IVideoService videos;
    private final CommentArchiveService archive;

    public TikTokStorageService(IAccountService accounts, IVideoService videos, CommentArchiveService archive) {
        this.accounts = accounts; this.videos = videos; this.archive = archive;
    }

    public List<Video> videos(String username) {
        Video query = new Video();
        query.setDouyinId(TikTokIdentity.accountKey(username));
        return videos.selectVideoList(query);
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveAccount(String serial, String username, Map<String, Object> info) {
        if (!TikTokIdentity.username(username).equals(TikTokIdentity.username((String) info.get("id")))) {
            throw new IllegalArgumentException("TikTok 页面用户名与任务不一致");
        }
        String key = TikTokIdentity.accountKey(username);
        Account query = new Account(); query.setDouyinId(key);
        List<Account> previous = accounts.selectAccountList(query);
        Account account = new Account();
        account.setDouyinId(key); account.setDevId(serial);
        Map<String, Object> snapshot = new LinkedHashMap<>(info);
        snapshot.put("platform", "tiktok");
        snapshot.put("video_count", videos.countVideos(key));
        account.setJsonString(JSON.toJSONString(snapshot));
        account.setUpdateTime(new Date());
        int affected;
        if (previous.isEmpty()) {
            account.setCreateTime(new Date());
            affected = accounts.insertAccount(account);
        } else {
            account.setOldString(previous.get(0).getJsonString());
            account.setOldTime(previous.get(0).getUpdateTime());
            affected = accounts.updateAccount(account);
        }
        requireWrite(affected);
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveVideo(String serial, String username, Map<String, Object> captured) throws Exception {
        String uid = TikTokIdentity.videoKey(String.valueOf(captured.get("raw_id")));
        Video old = videos.selectVideoByUId(uid);
        Video video = new Video();
        video.setUid(uid); video.setDouyinId(TikTokIdentity.accountKey(username)); video.setDevId(serial);
        video.setVideoIndex(old != null ? old.getVideoIndex() : ((Number) captured.get("video_index")).longValue());
        video.setImagePath((String) captured.get("screenshot_path"));
        video.setVideoPath((String) captured.get("video_path"));
        video.setJsonPath((String) captured.get("json_path"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (old != null && old.getJsonString() != null) metadata.putAll(JSON.parseObject(old.getJsonString()));
        captured.forEach((key, value) -> {
            if (!"comments".equals(key) && value != null) metadata.put(key, value);
        });
        // 保持现有视频详情/统计页读取的字段名。
        for (Map.Entry<String, String> field : Map.of("likes_count", "likes", "comments_count", "comments",
                "share_count", "shares", "collect_count", "collects").entrySet()) {
            if (captured.get(field.getKey()) != null) metadata.put(field.getValue(), captured.get(field.getKey()));
        }
        metadata.put("platform", "tiktok"); metadata.put("uid", uid);
        video.setJsonString(JSON.toJSONString(metadata));
        if (captured.containsKey("comments")) {
            Map<String, Object> unique = new LinkedHashMap<>();
            if (old != null && old.getContent() != null && old.getContent().startsWith("[")) {
                for (Object row : JSON.parseArray(old.getContent())) unique.put(JSON.toJSONString(row), row);
            }
            for (Object row : (List<?>) captured.get("comments")) {
                // Pending profiles stay in this run's memory until enrichment. Archiving one
                // now would create a second identity when its real user_uid is discovered.
                if (Boolean.TRUE.equals(captured.get("comment_profiles_enabled")) && row instanceof Map<?, ?> fields
                        && !Boolean.TRUE.equals(captured.get("comment_collection_finished"))
                        && Objects.toString(fields.get("user_uid"), "").isBlank()) continue;
                unique.put(JSON.toJSONString(row), row);
            }
            video.setContent(JSON.toJSONString(unique.values()));
        }
        if (old == null) {
            video.setCreateTime(new Date()); requireWrite(videos.insertVideo(video));
        } else {
            video.setId(old.getId()); requireWrite(videos.updateVideo(video));
        }
        // 与抖音共用已存在的事务转存逻辑；失败时保留/回滚源快照，不能把缺失评论记成完成。
        Video saved = videos.selectVideoByUId(uid);
        if (saved == null) throw new IllegalStateException("TikTok 视频写入后无法读取: " + uid);
        archive.archive(saved);
    }

    public static boolean complete(Video video, String options) {
        JSONObject metadata = video.getJsonString() == null ? new JSONObject() : JSON.parseObject(video.getJsonString());
        if (options.contains("视频") && !TikTokRecordingIntegrity.complete(video)) return false;
        if (options.contains("评论") && !metadata.getBooleanValue("comment_collection_finished") && !metadata.getBooleanValue("comments_complete")) return false;
        return video.getUid() != null && video.getUid().startsWith("tiktok:");
    }

    private static void requireWrite(int affected) {
        if (affected != 1) throw new IllegalStateException("TikTok 数据写入失败，影响行数=" + affected);
    }
}
