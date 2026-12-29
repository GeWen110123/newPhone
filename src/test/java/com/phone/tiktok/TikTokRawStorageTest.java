package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.module.domain.*;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokRawStorageTest {
    @TempDir Path directory;
    @Test void legacyInputsPersistRawAddressPublisherVideoAndCommentIdentifiers() throws Exception {
        try(var local=new TikTokLocalStore(directory.resolve("raw"))) {
            String serial=DeviceProfiles.tiktokSerial(),id="7705355721189199125";
            local.storage.saveLocation(serial,"tiktok:place:SENSO-JI",Map.of("id","tiktok:place:SENSO-JI","address","SENSO-JI","nickname","SENSO-JI"));
            var place=JSON.parseObject(local.jdbc.queryForObject("select json_string from account where douyin_id='SENSO-JI'",String.class));
            assertEquals("SENSO-JI",place.getString("id"));assertEquals("",place.getString("nickname"));assertEquals("SENSO-JI",place.getString("address"));
            local.storage.saveAccount(serial,"tiktok:publisher",Map.of("id","tiktok:publisher","nickname","Actual publisher"));
            assertEquals("publisher",JSON.parseObject(local.jdbc.queryForObject("select json_string from account where douyin_id='publisher'",String.class)).getString("id"));
            var captured=Map.<String,Object>of("raw_id","tiktok:"+id,"uid","tiktok:"+id,"author","tiktok:publisher","video_index",1,
                    "place_key","tiktok:place:SENSO-JI","comment_collection_finished",true,
                    "publisher_info",Map.of("id","tiktok:publisher"),
                    "comments",List.of(Map.of("user_uid","tiktok:visitor","nickname","Visitor","text","Keep tiktok: in actual text","time","1d")));
            local.storage.saveLocationVideo(serial,"tiktok:place:SENSO-JI",captured);
            local.storage.saveLocationVideo(serial,"SENSO-JI",captured);
            var row=local.storage.locationVideos("SENSO-JI").get(0);
            assertEquals(id,row.getUid());assertEquals("SENSO-JI",row.getAddress());assertEquals("publisher",row.getDouyinId());
            var metadata=JSON.parseObject(row.getJsonString());assertEquals(id,metadata.getString("uid"));assertEquals("SENSO-JI",metadata.getString("place_key"));
            assertEquals("publisher",metadata.getJSONObject("publisher_info").getString("id"));
            assertEquals(1,local.jdbc.queryForObject("select count(*) from comment",Integer.class));
            var comment=local.jdbc.queryForMap("select uid,user_uid,user_douyin,comment_text from comment");
            assertEquals(id,comment.get("uid"));assertEquals("visitor",comment.get("user_uid"));assertEquals("publisher",comment.get("user_douyin"));
            assertEquals("Keep tiktok: in actual text",comment.get("comment_text"));
            assertTrue(TikTokStorageService.complete(row,"基本信息,评论"));
            assertEquals("comments_192_168_0_27_5555_"+id+".json",TikTokPaths.comments(directory,serial,id).getFileName().toString());
        }
    }
    @Test void rawIdsNeverSilentlyOverwriteExistingDouyinSnapshots() throws Exception {
        try(var local=new TikTokLocalStore(directory.resolve("collision"))) {
            local.jdbc.update("insert into account(douyin_id,json_string) values('same.user','DOUYIN_ACCOUNT')");
            local.jdbc.update("insert into video(uid,douyin_id,json_string) values('1234567890123456789','same.user','DOUYIN_VIDEO')");
            assertThrows(IllegalStateException.class,()->local.storage.saveAccount("device","same.user",Map.of("id","same.user")));
            assertThrows(IllegalStateException.class,()->local.storage.saveVideo("device","same.user",Map.of("raw_id","1234567890123456789","video_index",1)));
            assertEquals("DOUYIN_ACCOUNT",local.jdbc.queryForObject("select json_string from account",String.class));
            assertEquals("DOUYIN_VIDEO",local.jdbc.queryForObject("select json_string from video",String.class));
        }
    }
    @Test void taskAndLogIdentifiersUseRawValuesWhileOtherDevicesRemainUntouched() {
        var task=new VideoTags();task.setDevId(DeviceProfiles.tiktokSerial());task.setTags("地址,视频");task.setDouyinId("tiktok:place:SENSO-JI");
        task.setUserId("tiktok:parent,任务列表");
        TikTokTaskRouter.normalizeTask(task);assertEquals("SENSO-JI",task.getDouyinId());
        assertEquals("parent,任务列表",task.getUserId());
        var log=new RunLog();log.setDevId(DeviceProfiles.tiktokSerial());log.setDouyinId("tiktok:place:SENSO-JI");log.setUserId("tiktok:publisher");log.setRuningDetail("启动抖音获取tiktok:place:SENSO-JI数据");
        new TikTokTaskRouter(mock(TikTokTaskService.class),TikTokTestExecutors.direct()).platformLog(log);
        assertEquals("SENSO-JI",log.getDouyinId());assertEquals("publisher",log.getUserId());assertEquals("启动TikTok获取SENSO-JI数据",log.getRuningDetail());
        log.setDevId("emulator-5554");log.setDouyinId("tiktok:literal");new TikTokTaskRouter(mock(TikTokTaskService.class),TikTokTestExecutors.direct()).platformLog(log);
        assertEquals("tiktok:literal",log.getDouyinId());
    }
}
