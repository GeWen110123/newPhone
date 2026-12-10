package com.phone.adb;

import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class TikTokDatabaseTest {
    @TempDir Path output;

    @Test void actualMappersMergeRepeatedSnapshotsAndKeepDouyinRowsUnchanged() throws Exception {
        String user = "same.user", raw = "1234567890123456789";
        try (var local = new TikTokLocalStore(output.resolve("collection"))) {
            local.jdbc.update("insert into account(douyin_id,json_string) values(?,?)", user, "DOUYIN_ACCOUNT");
            local.jdbc.update("insert into video(uid,douyin_id,json_string) values(?,?,?)", raw, user, "DOUYIN_VIDEO");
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
            assertEquals(1, local.jdbc.queryForObject("select count(*) from video where uid=?", Integer.class, "tiktok:" + raw));
            assertEquals("DOUYIN_ACCOUNT", local.jdbc.queryForObject("select json_string from account where douyin_id=?", String.class, user));
            assertEquals("DOUYIN_VIDEO", local.jdbc.queryForObject("select json_string from video where uid=?", String.class, raw));
            assertTrue(local.storage.videos(user).get(0).getContent().isEmpty());
            var metadata = JSON.parseObject(local.storage.videos(user).get(0).getJsonString());
            assertTrue(metadata.getBooleanValue("comments_complete"));
            assertEquals(2, metadata.getIntValue("comments_imported_count"));
            assertEquals("tiktok:" + user, local.jdbc.queryForObject("select user_douyin from comment limit 1", String.class));
        }
    }
}
