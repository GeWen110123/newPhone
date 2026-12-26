package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.module.domain.Account;
import com.phone.module.domain.Video;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TikTokStorageTest {
    @Test void finishedPassKeepsCommentTextEvenWhenProfileCouldNotBeFetched() throws Exception {
        var videos=mock(IVideoService.class);var archive=mock(CommentArchiveService.class);
        var storage=new TikTokStorageService(mock(IAccountService.class),videos,archive);
        Video old=new Video();old.setUid("1234567890123456789");old.setId(4L);old.setVideoIndex(1L);
        old.setDevId("serial");
        when(videos.selectVideoByUId(old.getUid())).thenReturn(old);when(videos.updateVideo(any())).thenReturn(1);
        storage.saveVideo("serial","same.user",Map.of("raw_id","1234567890123456789","video_index",1,
                "comment_profiles_enabled",true,"comment_collection_finished",true,
                "comments",List.of(Map.of("nickname","unavailable","text","actual comment","profile_error","not accessible"))));
        var captured=ArgumentCaptor.forClass(Video.class);verify(videos).updateVideo(captured.capture());
        assertEquals("actual comment",JSON.parseArray(captured.getValue().getContent()).getJSONObject(0).getString("text"));
    }
    @Test void pendingProfileStaysInMemoryUntilThePassEnds() throws Exception {
        IVideoService videos = mock(IVideoService.class);
        var archive = mock(CommentArchiveService.class);
        var storage = new TikTokStorageService(mock(IAccountService.class), videos, archive);
        Video old = new Video(); old.setId(7L); old.setUid("1234567890123456789"); old.setVideoIndex(1L);
        old.setDevId("serial");
        when(videos.selectVideoByUId(old.getUid())).thenReturn(old);
        when(videos.updateVideo(any())).thenReturn(1);
        storage.saveVideo("serial", "same.user", Map.of("raw_id", "1234567890123456789", "video_index", 1,
                "comment_profiles_enabled", true, "comments", List.of(Map.of("nickname", "pending", "text", "waiting"),
                        Map.of("nickname", "ready", "text", "saved", "user_uid", "ready"))));
        var captured = ArgumentCaptor.forClass(Video.class); verify(videos).updateVideo(captured.capture());
        var comments = JSON.parseArray(captured.getValue().getContent());
        assertEquals(1, comments.size()); assertEquals("ready", comments.getJSONObject(0).getString("user_uid"));
    }
    @Test void missingRecordingFailsButCommentProfileCompletenessDoesNotBlockFinishedPass() {
        Video video = new Video(); video.setUid("1234567890123456789"); video.setVideoPath("/profile/tiktok/missing.mp4");
        video.setJsonString("{\"recording_complete\":true,\"recording_duration_seconds\":30}");
        assertFalse(TikTokStorageService.complete(video, "视频"));
        video.setJsonString("{\"comments_complete\":true,\"comment_profiles_enabled\":true,\"comment_profiles_complete\":false}");
        assertTrue(TikTokStorageService.complete(video, "评论"));
        video.setJsonString("{\"comments_complete\":false,\"comment_collection_finished\":true}");
        assertTrue(TikTokStorageService.complete(video,"评论"));
    }
    @Test void savesRawAccountKeyAndKeepsPreviousSnapshot() {
        IAccountService accounts = mock(IAccountService.class);
        IVideoService videos = mock(IVideoService.class);
        var storage = new TikTokStorageService(accounts, videos, mock(CommentArchiveService.class));
        Account old = new Account(); old.setJsonString("{\"id\":\"same.user\",\"fans_count\":\"10\"}");
        old.setDevId("serial");
        when(accounts.selectAccountList(any())).thenReturn(List.of(old));
        when(accounts.updateAccount(any())).thenReturn(1);
        storage.saveAccount("serial", "same.user", Map.of("id", "same.user", "fans_count", "11"));
        var captured = ArgumentCaptor.forClass(Account.class);
        verify(accounts).updateAccount(captured.capture());
        assertEquals("same.user", captured.getValue().getDouyinId());
        assertEquals(old.getJsonString(), captured.getValue().getOldString());
        assertEquals("tiktok", JSON.parseObject(captured.getValue().getJsonString()).getString("platform"));
        var query = ArgumentCaptor.forClass(Account.class);
        verify(accounts).selectAccountList(query.capture());
        assertEquals("same.user", query.getValue().getDouyinId());
    }

    @Test void videoUpsertKeepsOriginalIndexRecordingAndCommentHistory() throws Exception {
        IVideoService videos = mock(IVideoService.class);
        CommentArchiveService archive = mock(CommentArchiveService.class);
        var storage = new TikTokStorageService(mock(IAccountService.class), videos, archive);
        String raw = "1234567890123456789";
        Video old = new Video(); old.setId(4L); old.setUid(raw); old.setVideoIndex(2L);
        old.setDevId("serial");
        old.setContent("[{\"nickname\":\"甲\",\"text\":\"已有评论\"}]");
        old.setJsonString("{\"recording_complete\":true,\"recording_duration_seconds\":40}");
        when(videos.selectVideoByUId(raw)).thenReturn(old);
        when(videos.updateVideo(any())).thenReturn(1);
        storage.saveVideo("serial", "same.user", Map.of("raw_id", raw, "video_index", 1, "likes_count", "123",
                "comments", List.of(Map.of("nickname", "乙", "text", "新增评论")), "comments_complete", false));
        var captured = ArgumentCaptor.forClass(Video.class);
        verify(videos).updateVideo(captured.capture());
        Video update = captured.getValue();
        assertEquals("same.user", update.getDouyinId());
        assertEquals(2L, update.getVideoIndex());
        assertEquals(2, JSON.parseArray(update.getContent()).size());
        assertTrue(JSON.parseObject(update.getJsonString()).getBooleanValue("recording_complete"));
        assertEquals("123", JSON.parseObject(update.getJsonString()).getString("likes"));
        assertNull(update.getVideoPath(), "原 Mapper 通过 null 保留已有录屏路径");
        verify(archive).archive(old);
    }

    @Test void persistenceFailureIsNotAcceptedAsCollectionSuccess() {
        IAccountService accounts = mock(IAccountService.class);
        when(accounts.selectAccountList(any())).thenReturn(List.of());
        var storage = new TikTokStorageService(accounts, mock(IVideoService.class), mock(CommentArchiveService.class));
        assertThrows(IllegalStateException.class, () -> storage.saveAccount("serial", "same.user", Map.of("id", "same.user")));
        verify(accounts).insertAccount(any());
    }
}
