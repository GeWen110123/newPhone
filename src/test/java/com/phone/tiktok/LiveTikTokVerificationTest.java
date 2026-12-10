package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.common.config.RuoYiConfig;
import com.phone.module.domain.*;
import com.phone.module.mapper.*;
import com.phone.module.service.*;
import com.phone.module.service.impl.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.openqa.selenium.OutputType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 显式开启才操作蓝叠；所有持久化均使用本地 H2，不连接生产数据库/Redis。 */
@EnabledIfEnvironmentVariable(named = "TIKTOK_LIVE_TEST", matches = "true")
class LiveTikTokVerificationTest {
    @Test void verifiesRealUiAndProductionMappersAgainstLocalDatabase() throws Exception {
        String username = AndroidCollector.setting("TIKTOK_LIVE_USERNAME", "edsheeran");
        String options = AndroidCollector.setting("TIKTOK_LIVE_OPTIONS", "基本信息");
        Path output = Path.of(AndroidCollector.setting("TIKTOK_LIVE_OUTPUT", "target/tiktok-live"))
                .toAbsolutePath().resolve(Long.toString(System.currentTimeMillis()));
        Files.createDirectories(output);
        Object oldOutput = ReflectionTestUtils.getField(RuoYiConfig.class, "profile");
        ReflectionTestUtils.setField(RuoYiConfig.class, "profile", output.toString());
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:file:" + output.resolve("collection").toString().replace('\\', '/')
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("create table if not exists account(id bigint auto_increment primary key,douyin_id varchar(100),dev_id varchar(100),"
                + "create_time timestamp,update_time timestamp,json_string text,old_string text,old_time timestamp)");
        jdbc.execute("create table if not exists video(id bigint auto_increment primary key,uid varchar(100),address varchar(255),"
                + "douyin_id varchar(100),content text,video_index bigint,dev_id varchar(100),create_time timestamp,"
                + "video_path varchar(1000),image_path varchar(1000),json_string text,json_path varchar(1000))");
        jdbc.execute("create table if not exists comment(id bigint auto_increment primary key,uid varchar(100),user_douyin varchar(100),"
                + "user_uid varchar(100),nickname varchar(255),gender varchar(20),age varchar(20),real_name varchar(255),"
                + "signature text,fans_count varchar(100),follow_count varchar(100),likes_count varchar(100),works_count varchar(100),"
                + "profile_text text,ip_location varchar(255),region varchar(255),touxiang varchar(1000),zhuye varchar(1000),"
                + "comment_text text,reply_to varchar(255),comment_time varchar(255),status varchar(20),create_time timestamp)");
        if (jdbc.queryForObject("select count(*) from account where douyin_id=?", Integer.class, username) == 0) {
            jdbc.update("insert into account(douyin_id,json_string) values(?,?)", username, "DOUYIN_SENTINEL");
        }
        Configuration config = new Configuration(new Environment("local-live", new JdbcTransactionFactory(), database));
        config.getTypeAliasRegistry().registerAliases("com.phone.module.domain");
        for (String name : List.of("AccountMapper", "VideoMapper", "CommentMapper")) {
            String resource = "/mapper/module/" + name + ".xml";
            try (var stream = getClass().getResourceAsStream(resource)) {
                new XMLMapperBuilder(stream, config, resource, config.getSqlFragments()).parse();
            }
        }
        var factory = new SqlSessionFactoryBuilder().build(config);
        TikTokDevice device = "adb".equalsIgnoreCase(AndroidCollector.setting("TIKTOK_TRANSPORT", "adb"))
                ? new TikTokDevice.Adb(DeviceProfiles.tiktokSerial())
                : new TikTokDevice.Appium(new TikTokCollector().connect(DeviceProfiles.tiktokSerial()), DeviceProfiles.tiktokSerial());
        try (var session = factory.openSession(true); var crawler = new TikTokCrawler(device, DeviceProfiles.tiktokSerial(), Path.of(DouyinPathUtils.resolve("tiktok")))) {
            var accounts = new AccountServiceImpl();
            ReflectionTestUtils.setField(accounts, "accountMapper", session.getMapper(AccountMapper.class));
            var videos = new VideoServiceImpl();
            ReflectionTestUtils.setField(videos, "videoMapper", session.getMapper(VideoMapper.class));
            var comments = new CommentServiceImpl();
            ReflectionTestUtils.setField(comments, "commentMapper", session.getMapper(CommentMapper.class));
            var storage = new TikTokStorageService(accounts, videos, new CommentArchiveService(database, comments));
            try {
                Map<String, Object> profile = crawler.account(username);
                Files.writeString(output.resolve("profile.json"), JSON.toJSONString(profile, true));
                storage.saveAccount(DeviceProfiles.tiktokSerial(), username, profile);
                storage.saveAccount(DeviceProfiles.tiktokSerial(), username, profile);
                assertEquals(1, jdbc.queryForObject("select count(*) from account where douyin_id=?", Integer.class, TikTokIdentity.accountKey(username)));
                assertEquals("DOUYIN_SENTINEL", jdbc.queryForObject("select json_string from account where douyin_id=?", String.class, username));
                if (options.contains("评论") || options.contains("视频") || options.contains("前六条")) {
                    TikTokCrawler.Result result = crawler.videos(username, options, profile, storage);
                    Files.writeString(output.resolve("result.json"), JSON.toJSONString(result.videos(), true));
                    Files.writeString(output.resolve("result-state.json"), JSON.toJSONString(Map.of("complete", result.complete(),
                            "message", result.message(), "options", options, "captured", result.videos().size()), true));
                    Files.writeString(output.resolve("stored-videos.json"), JSON.toJSONString(storage.videos(username), true));
                    if (options.contains("评论")) for (Map<String, Object> captured : result.videos()) {
                        Path resultFile=TikTokPaths.comments(output.resolve("tiktok"),DeviceProfiles.tiktokSerial(),captured.get("raw_id").toString());
                        assertTrue(Files.isRegularFile(resultFile),"结束后应保存本次最终评论结果");
                        assertTrue(JSON.parseObject(Files.readString(resultFile)).getBooleanValue("collection_finished"),"最终结果不能作为续采断点");
                    }
                    assertFalse(storage.videos(username).isEmpty(), "没有实际保存任何作品");
                    int before = jdbc.queryForObject("select count(*) from video", Integer.class);
                    if (options.contains("前六条")) assertTrue(before <= 6, "前六条任务超出六条上限");
                    if (options.contains("前六条") && !options.contains("视频") && !options.contains("评论")) {
                        long works = Long.parseLong(profile.get("works_count").toString());
                        assertEquals(works < 0 ? 6 : (int) Math.min(6, works), before, "未实际取得目标前六条作品");
                        assertTrue(result.complete(), "前六条作品信息尚未全部取得");
                    }
                    for (Map<String, Object> captured : result.videos()) storage.saveVideo(DeviceProfiles.tiktokSerial(), username, captured);
                    assertEquals(before, jdbc.queryForObject("select count(*) from video", Integer.class), "重复保存产生了重复视频");
                    if (options.contains("评论")) assertTrue(jdbc.queryForObject("select count(*) from comment", Integer.class) > 0, "未采集到真实评论");
                    if (options.contains("评论") && Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_COMMENT_PROFILE_ENABLED", "true"))) {
                        assertTrue(jdbc.queryForObject("select count(*) from comment where user_uid is not null and user_uid<>''", Integer.class) > 0,
                                "评论者主页资料未实际获取");
                    }
                    System.out.printf("[tiktok-live] username=%s videos=%d comments=%d complete=%s output=%s%n", username, before,
                            jdbc.queryForObject("select count(*) from comment", Integer.class), result.complete(), output);
                } else System.out.printf("[tiktok-live] username=%s exactProfile=true localAccountUpsert=true douyinUnchanged=true output=%s%n", username, output);
                Files.writeString(output.resolve("database-summary.json"), JSON.toJSONString(Map.of("username", username,
                        "accounts", jdbc.queryForObject("select count(*) from account", Integer.class),
                        "videos", jdbc.queryForObject("select count(*) from video", Integer.class),
                        "comments", jdbc.queryForObject("select count(*) from comment", Integer.class)), true));
            } catch (Throwable error) {
                try { Files.writeString(output.resolve("failure.xml"), device.source());
                    Files.write(output.resolve("failure.png"), device.screenshot()); }
                catch (Exception diagnostic) { error.addSuppressed(diagnostic); }
                throw error;
            }
        } finally { ReflectionTestUtils.setField(RuoYiConfig.class, "profile", oldOutput); }
    }
}
