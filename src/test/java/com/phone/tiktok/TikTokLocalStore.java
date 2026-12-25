package com.phone.adb;

import com.phone.module.mapper.*;
import com.phone.module.service.*;
import com.phone.module.service.impl.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

/** 真实业务 Mapper + 本地 H2，供离线和实机验收共同使用。 */
final class TikTokLocalStore implements AutoCloseable {
    final JdbcTemplate jdbc;
    final TikTokStorageService storage;
    private final SqlSession session;

    TikTokLocalStore(Path file) throws Exception {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:file:" + file.toAbsolutePath().toString().replace('\\', '/')
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        jdbc = new JdbcTemplate(database);
        jdbc.execute("create table if not exists account(id bigint auto_increment primary key,douyin_id varchar(100),dev_id varchar(100),"
                + "create_time timestamp,update_time timestamp,json_string text,old_string text,old_time timestamp)");
        jdbc.execute("create table if not exists video(id bigint auto_increment primary key,uid varchar(100),address varchar(255),"
                + "douyin_id varchar(100),content text,video_index bigint,dev_id varchar(100),create_time timestamp,"
                + "video_path varchar(1000),image_path varchar(1000),json_string text,json_path varchar(1000))");
        jdbc.execute("create table if not exists address_video(uid varchar(100),address varchar(255),video_index bigint,dev_id varchar(100),douyin_id varchar(100),"
                +"create_time timestamp,content text,video_path varchar(1000),image_path varchar(1000),json_string text,json_path varchar(1000),"
                +"follow_count bigint,fans_count bigint,likes_count bigint,ip_address varchar(255),primary key(uid,address))");
        jdbc.execute("create table if not exists comment(id bigint auto_increment primary key,uid varchar(100),user_douyin varchar(100),"
                + "user_uid varchar(100),nickname varchar(255),gender varchar(20),age varchar(20),real_name varchar(255),"
                + "signature text,fans_count varchar(100),follow_count varchar(100),likes_count varchar(100),works_count varchar(100),"
                + "profile_text text,ip_location varchar(255),region varchar(255),touxiang varchar(1000),zhuye varchar(1000),"
                + "comment_text text,reply_to varchar(255),comment_time varchar(255),status varchar(20),create_time timestamp)");
        Configuration config = new Configuration(new Environment("local-tiktok", new JdbcTransactionFactory(), database));
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.getTypeAliasRegistry().registerAliases("com.phone.module.domain");
        for (String name : List.of("AccountMapper", "VideoMapper", "CommentMapper","AddressVideoMapper")) {
            String resource = "/mapper/module/" + name + ".xml";
            try (var stream = getClass().getResourceAsStream(resource)) {
                new XMLMapperBuilder(stream, config, resource, config.getSqlFragments()).parse();
            }
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession(true);
        var accounts = new AccountServiceImpl();
        ReflectionTestUtils.setField(accounts, "accountMapper", session.getMapper(AccountMapper.class));
        var videos = new VideoServiceImpl();
        ReflectionTestUtils.setField(videos, "videoMapper", session.getMapper(VideoMapper.class));
        var comments = new CommentServiceImpl();
        ReflectionTestUtils.setField(comments, "commentMapper", session.getMapper(CommentMapper.class));
        storage = new TikTokStorageService(accounts, videos, new CommentArchiveService(database, comments));
        var addressVideos=new AddressVideoServiceImpl();
        ReflectionTestUtils.setField(addressVideos,"addressVideoMapper",session.getMapper(AddressVideoMapper.class));
        storage.setAddressVideoService(addressVideos);
    }

    public void close() { session.close(); }
}
