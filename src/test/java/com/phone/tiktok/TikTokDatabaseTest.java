package com.phone.adb;

import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class TikTokDatabaseTest {
    @TempDir Path output;

    @Test void localCaptureIdsPersistTheActualContentWithoutAPlatformId() throws Exception {
        try(var local=new TikTokLocalStore(output.resolve("fallback"))) {
            String id=TikTokIdentity.localVideoId();
            Map<String,Object> data=new LinkedHashMap<>();
            data.put("raw_id",id);data.put("video_index",1);data.put("video_id_source","local_capture");
            data.put("platform_video_id","");data.put("comment_collection_finished",true);
            data.put("comments",List.of(Map.of("nickname","实际评论者","text","链接失败后保留的实际评论")));
            local.storage.saveVideo("device","same.user",data);
            local.storage.saveVideo("device","same.user",data);
            assertEquals(1,local.jdbc.queryForObject("select count(*) from video",Integer.class));
            assertEquals(id,local.jdbc.queryForObject("select uid from video",String.class));
            var metadata=JSON.parseObject(local.jdbc.queryForObject("select json_string from video",String.class));
            assertEquals("local_capture",metadata.getString("video_id_source"));assertEquals("",metadata.getString("platform_video_id"));
            assertEquals(1,local.jdbc.queryForObject("select count(*) from comment",Integer.class));
            assertEquals("链接失败后保留的实际评论",local.jdbc.queryForObject("select comment_text from comment",String.class));
        }
    }

    @Test void actualMappersMergeRepeatedSnapshotsAndKeepDouyinRowsUnchanged() throws Exception {
        String user = "same.user", raw = "1234567890123456789";
        try (var local = new TikTokLocalStore(output.resolve("collection"))) {
            local.jdbc.update("insert into account(douyin_id,json_string) values(?,?)", "douyin.user", "DOUYIN_ACCOUNT");
            local.jdbc.update("insert into video(uid,douyin_id,json_string) values(?,?,?)", "9876543210987654321", "douyin.user", "DOUYIN_VIDEO");
            local.storage.saveAccount("device", user, Map.of("id", user, "fans_count", "10"));
            local.storage.saveAccount("device", user, Map.of("id", user, "fans_count", "11"));
            Map<String, Object> first = new LinkedHashMap<>(Map.of("raw_id", raw, "video_index", 1,
                    "comments_count", "2", "comments_complete", false,
                    "comments", List.of(Map.of("nickname", "用户甲🤭", "text", "评论一", "time", "1d"))));
            local.storage.saveVideo("device", user, first);
            assertEquals(1, local.jdbc.queryForObject("select count(*) from comment", Integer.class));
            first.put("comments", List.of(Map.of("nickname", "用户甲🤭", "text", "评论一", "time", "1d"),
                    Map.of("nickname", "用户乙", "text", "评论二", "time", "2h")));
            first.put("comments_complete", true);
            local.storage.saveVideo("device", user, first);
            local.storage.saveVideo("device", user, first);
            assertEquals(2, local.jdbc.queryForObject("select count(*) from comment", Integer.class));
            assertEquals(1, local.jdbc.queryForObject("select count(*) from video where uid=?", Integer.class, raw));
            assertEquals("DOUYIN_ACCOUNT", local.jdbc.queryForObject("select json_string from account where douyin_id=?", String.class, "douyin.user"));
            assertEquals("DOUYIN_VIDEO", local.jdbc.queryForObject("select json_string from video where uid=?", String.class, "9876543210987654321"));
            assertTrue(local.storage.videos(user).get(0).getContent().isEmpty());
            var metadata = JSON.parseObject(local.storage.videos(user).get(0).getJsonString());
            assertTrue(metadata.getBooleanValue("comments_complete"));
            assertEquals(2, metadata.getIntValue("comments_imported_count"));
            assertEquals(user, local.jdbc.queryForObject("select user_douyin from comment limit 1", String.class));
        }
    }
}
