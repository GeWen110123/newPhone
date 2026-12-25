package com.phone.module.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.phone.common.exception.CustomException;
import com.phone.framework.web.exception.GlobalExceptionHandler;
import com.phone.module.controller.DataExportController;
import com.phone.module.mapper.DataExportMapper;
import com.phone.module.service.DataExportService;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实 MyBatis XML + H2 + 临时原始附件，解包核对导出内容并验证 HTTP 下载。 */
class DataExportTest {
    @TempDir Path temporary;
    private Path output;
    private final ObjectMapper json = new ObjectMapper();
    private SqlSession session;
    private JdbcTemplate jdbc;
    private DataExportService service;
    private MockMvc mvc;

    @BeforeEach void setup() throws Exception {
        output = Files.createDirectory(temporary.resolve("采集目录"));
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:export-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("export-schema.sql")).execute(database);
        jdbc = new JdbcTemplate(database);
        Configuration config = new Configuration(new Environment("export-test", new JdbcTransactionFactory(), database));
        config.getTypeAliasRegistry().registerAliases("com.phone.module.domain");
        for (String name : List.of("AccountMapper", "VideoMapper", "AddressVideoMapper", "CommentMapper",
                "AccountContentMapper", "AddressAccountContentMapper", "AccountIpMapper", "AiPersonaProfileMapper", "DataExportMapper")) {
            String resource = "/mapper/module/" + name + ".xml";
            try (var stream = getClass().getResourceAsStream(resource)) {
                assertNotNull(stream, resource);
                new XMLMapperBuilder(stream, config, resource, config.getSqlFragments()).parse();
            }
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession(true);
        service = new DataExportService(session.getMapper(DataExportMapper.class), json, output.toString());
        mvc = MockMvcBuilders.standaloneSetup(new DataExportController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach void close() {
        session.close();
        jdbc.execute("shutdown");
    }

    @Test void personContainsOriginalFilesFullProfilesPersonaRelationsAndAllComments() throws Exception {
        account("人员甲", "{\"nickname\":\"测试甲😀\",\"touxiang\":\"/profile/头像.png\"}");
        Files.write(output.resolve("头像.png"), new byte[]{9, 8, 7});
        byte[] rawVideo = {0, 1, 2, 3, -1, 7};
        Files.write(output.resolve("原始视频.mp4"), rawVideo);
        Files.writeString(output.resolve("评论.json"), "[{\"text\":\"原始评论😀\"}]", StandardCharsets.UTF_8);
        Files.writeString(output.resolve("采集结果.json"), "{\"collection_finished\":true}", StandardCharsets.UTF_8);
        jdbc.update("update account set old_string=?,old_time=current_timestamp where douyin_id=?", "历史资料原文", "人员甲");
        jdbc.update("insert into video(uid,douyin_id,video_path,json_path,json_string,content) values(?,?,?,?,?,?)",
                "video-1", "人员甲", "/profile/原始视频.mp4", "/profile/评论.json", "{\"likes\":100,\"capture_snapshot_path\":\"/profile/采集结果.json\"}", "原评论快照");
        jdbc.update("insert into ai_persona_profile(douyin_id,status,content,model) values(?,?,?,?)", "人员甲", "1", "# 画像\n中文正文😀", "test-model");
        jdbc.update("insert into account_ip(douyin_id,ip_address) values(?,?)", "人员甲", "上海");
        jdbc.update("insert into account_content(douyin_id,account_name,json_string,count,v_uid) values(?,?,?,?,?)",
                "评论人", "人员甲", "{\"nickname\":\"评论人\"}", 29, "video-1");
        follow("人员甲", "好友", 1);
        fan("人员甲", "好友", 1);
        follow("人员甲", "单向关注", 2);
        follow("仅关注甲", "人员甲", 3);
        for (int i = 0; i < 31; i++) {
            jdbc.update("insert into comment(uid,nickname,comment_text) values(?,?,?)", "video-1", "用户" + i, "评论😀" + i);
        }
        account("无关人员", "{\"nickname\":\"不能混入\"}");
        try (var archive = service.exportPerson(" 人员甲 ")) {
            Map<String, byte[]> entries = unzip(Files.readAllBytes(archive.getPath()));
            JsonNode manifest = tree(entries, "manifest.json");
            String folder = manifest.path("persons").path("人员甲").asText();
            assertEquals(1, manifest.path("persons").size());
            assertEquals("历史资料原文", tree(entries, folder + "personal-info.json").get(0).path("oldString").asText());
            assertEquals(31, tree(entries, folder + "comments.json").size());
            assertEquals(29, tree(entries, folder + "interactions.json").get(0).path("count").asInt());
            assertEquals("上海", tree(entries, folder + "ip-history.json").get(0).path("ipAddress").asText());
            assertEquals("1", tree(entries, folder + "ai-persona.json").path("status").asText());
            assertEquals("# 画像\n中文正文😀", new String(entries.get(folder + "ai-persona.md"), StandardCharsets.UTF_8));
            JsonNode relations = tree(entries, folder + "social-relations.json");
            assertEquals(List.of("好友"), json.convertValue(relations.path("mutualFriendIds"), List.class));
            assertEquals(3, relations.path("followingRecords").size());
            assertTrue(relations.path("followerIds").toString().contains("仅关注甲"));
            assertEquals(0, manifest.path("unavailableFileCount").asInt());
            JsonNode file = findFile(manifest, "/profile/原始视频.mp4");
            assertTrue(file.path("entry").asText().endsWith(".mp4"));
            assertArrayEquals(rawVideo, entries.get(file.path("entry").asText()));
            assertEquals(4, manifest.path("files").size());
            assertEquals("EXPORTED",findFile(manifest,"/profile/采集结果.json").path("status").asText());
        }
    }

    @Test void exportsAnArchivedImageCommentFrameWithItsAuthor() throws Exception {
        account("图片评论发布者","{}");Files.writeString(output.resolve("评论图片.png"),"original-visible-frame");
        jdbc.update("insert into video(uid,douyin_id) values(?,?)","image-video","图片评论发布者");
        jdbc.update("insert into comment(uid,user_uid,comment_text,profile_text) values(?,?,?,?)","image-video","tiktok:image.user","[图片/动图评论]",
                "{\"id\":\"image.user\",\"comment_image_path\":\"/profile/评论图片.png\"}");
        try(var archive=service.exportPerson("图片评论发布者")){
            var entries=unzip(Files.readAllBytes(archive.getPath()));var manifest=tree(entries,"manifest.json");
            var image=findFile(manifest,"/profile/评论图片.png");assertEquals("EXPORTED",image.path("status").asText());
            assertEquals("original-visible-frame",new String(entries.get(image.path("entry").asText()),StandardCharsets.UTF_8));
        }
    }

    @Test void addressIncludesEveryVideoFromSamePublisherAndRelatedPeopleOnly() throws Exception {
        account("发布者", "{\"nickname\":\"发布者\"}");
        account("其他地址发布者", "{}");
        jdbc.update("insert into address_video(uid,address,douyin_id,content) values(?,?,?,?)", "a1", "测试广场", "发布者", "旧快照");
        jdbc.update("insert into address_video(uid,address,douyin_id,content) values(?,?,?,?)", "a2", "测试广场", "发布者", "新快照");
        jdbc.update("insert into address_video(uid,address,douyin_id) values(?,?,?)", "other", "测试广场附近", "其他地址发布者");
        jdbc.update("insert into video(uid,address,douyin_id) values(?,?,?)", "legacy", "测试广场", "旧表发布者");
        jdbc.update("insert into address_account_content(a_v_id,douyin_id,json_string,count) values(?,?,?,?)",
                "a1", "只有评论资料的人员", "{\"nickname\":\"评论人😀\"}", 3);
        jdbc.update("insert into comment(uid,comment_text) values(?,?)", "a1", "第一条评论");
        jdbc.update("insert into comment(uid,user_uid,comment_text) values(?,?,?)", "a2", "评论表人员", "第二条评论");
        jdbc.update("insert into ai_persona_profile(douyin_id,status,content) values(?,?,?)", "评论表人员", "1", "评论人员画像");
        try (var archive = service.exportAddress("测试广场")) {
            var entries = unzip(Files.readAllBytes(archive.getPath()));
            assertEquals(2, tree(entries, "address/address-videos.json").size());
            assertEquals(1, tree(entries, "address/videos.json").size());
            assertEquals(2, tree(entries, "address/comments.json").size());
            JsonNode people = tree(entries, "manifest.json").path("persons");
            assertEquals(4, people.size());
            assertFalse(people.has("其他地址发布者"));
            String publisher = people.path("发布者").asText();
            assertEquals(2, tree(entries, publisher + "address-videos.json").size());
            String commenter = people.path("只有评论资料的人员").asText();
            assertTrue(tree(entries, commenter + "ai-persona.json").isNull());
            assertTrue(tree(entries, commenter + "address-interactions.json").get(0).path("jsonString").asText().contains("评论人😀"));
            String commentOnly = people.path("评论表人员").asText();
            assertEquals("评论人员画像", tree(entries, commentOnly + "ai-persona.json").path("content").asText());
        }
    }

    @Test void missingExternalAndOutsideFilesAreReportedWithoutLosingMetadata() throws Exception {
        account("附件测试", "{\"touxiang\":\"https://example.invalid/avatar.png\"}");
        Files.writeString(temporary.resolve("secret.txt"), "不可导出");
        jdbc.update("insert into video(uid,douyin_id,video_path,image_path,json_path) values(?,?,?,?,?)",
                "missing", "附件测试", "/profile/丢失.mp4", "/profile/../secret.txt", temporary.resolve("secret.txt").toString());
        try (var archive = service.exportPerson("附件测试")) {
            var entries = unzip(Files.readAllBytes(archive.getPath()));
            JsonNode manifest = tree(entries, "manifest.json");
            assertEquals("MISSING", findFile(manifest, "/profile/丢失.mp4").path("status").asText());
            assertEquals("OUTSIDE_OUTPUT_DIRECTORY", findFile(manifest, "/profile/../secret.txt").path("status").asText());
            assertEquals("OUTSIDE_OUTPUT_DIRECTORY", findFile(manifest, temporary.resolve("secret.txt").toString()).path("status").asText());
            assertEquals("EXTERNAL_URL", findFile(manifest, "https://example.invalid/avatar.png").path("status").asText());
            assertEquals(4, manifest.path("unavailableFileCount").asInt());
            assertTrue(entries.keySet().stream().noneMatch(n -> n.startsWith("files/")));
            assertTrue(entries.keySet().stream().noneMatch(n -> n.contains("..")));
        }
    }

    @Test void resolvesWebEncodedRelativeAndAbsolutePathsAndDoesNotOverwriteSameNamedFiles() throws Exception {
        account("路径测试", "{}");
        Files.createDirectory(output.resolve("one"));
        Files.createDirectory(output.resolve("two"));
        Files.writeString(output.resolve("one/视频 1.mp4"), "video-one");
        Files.writeString(output.resolve("two/视频 1.mp4"), "video-two");
        Files.writeString(output.resolve("原始.json"), "{}");
        jdbc.update("insert into video(uid,douyin_id,video_path,json_path) values(?,?,?,?)",
                "one", "路径测试", "/profile/one/%E8%A7%86%E9%A2%91%201.mp4", output.resolve("原始.json").toString());
        jdbc.update("insert into video(uid,douyin_id,video_path,json_path) values(?,?,?,?)",
                "two", "路径测试", "two/视频 1.mp4", output.resolve("原始.json").toString());
        try (var archive = service.exportPerson("路径测试")) {
            var entries = unzip(Files.readAllBytes(archive.getPath()));
            var manifest = tree(entries, "manifest.json");
            assertEquals(3, manifest.path("files").size());
            assertEquals(0, manifest.path("unavailableFileCount").asInt());
            assertEquals(3, entries.keySet().stream().filter(n -> n.startsWith("files/")).count());
            String first = findFile(manifest, "/profile/one/%E8%A7%86%E9%A2%91%201.mp4").path("entry").asText();
            String second = findFile(manifest, "two/视频 1.mp4").path("entry").asText();
            assertNotEquals(first, second);
            assertEquals("video-one", new String(entries.get(first), StandardCharsets.UTF_8));
            assertEquals("video-two", new String(entries.get(second), StandardCharsets.UTF_8));
        }
    }

    @Test void exportsFailedAndPendingPersonaWithoutCallingAi() throws Exception {
        for (String status : List.of("0", "2")) {
            jdbc.update("insert into ai_persona_profile(douyin_id,status,error_msg) values(?,?,?)", "画像" + status, status, "已有错误原因");
            try (var archive = service.exportPerson("画像" + status)) {
                var entries = unzip(Files.readAllBytes(archive.getPath()));
                String folder = tree(entries, "manifest.json").path("persons").path("画像" + status).asText();
                assertEquals(status, tree(entries, folder + "ai-persona.json").path("status").asText());
                assertEquals("已有错误原因", tree(entries, folder + "ai-persona.json").path("errorMsg").asText());
                assertFalse(entries.containsKey(folder + "ai-persona.md"));
            }
        }
    }

    @Test void includesProfileAttachmentsFromCommentsNotYetArchivedToCommentTable() throws Exception {
        Files.writeString(output.resolve("评论者截图.png"), "original-screenshot");
        String snapshot = "[{\"nickname\":\"尚未转存的评论人\",\"touxiang\":\"/profile/评论者截图.png\"}]";
        jdbc.update("insert into video(uid,douyin_id,content) values(?,?,?)", "snapshot", "快照发布者", snapshot);
        try (var archive = service.exportPerson("快照发布者")) {
            var entries = unzip(Files.readAllBytes(archive.getPath()));
            JsonNode manifest = tree(entries, "manifest.json");
            String folder = manifest.path("persons").path("快照发布者").asText();
            assertEquals(snapshot, tree(entries, folder + "videos.json").get(0).path("content").asText());
            String file = findFile(manifest, "/profile/评论者截图.png").path("entry").asText();
            assertEquals("original-screenshot", new String(entries.get(file), StandardCharsets.UTF_8));
        }
    }

    @Test void httpDownloadsPersonAndAddressAsValidZips() throws Exception {
        account("下载测试", "{}");
        jdbc.update("insert into address_video(uid,address,douyin_id) values(?,?,?)", "download", "下载地址", "下载测试");
        for (var request : List.of(post("/module/export/person").param("douyinId", "下载测试"),
                post("/module/export/address").param("address", "下载地址"))) {
            var response = mvc.perform(request).andExpect(status().isOk())
                    .andExpect(content().contentType("application/zip"))
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().exists("Content-Disposition"))
                    .andReturn().getResponse();
            assertEquals(response.getContentAsByteArray().length, response.getContentLengthLong());
            assertTrue(response.getHeader("Content-Disposition").contains("filename*=utf-8''"));
            assertTrue(unzip(response.getContentAsByteArray()).containsKey("manifest.json"));
        }
    }

    @Test void rejectsBlankAndUnknownTargetsBeforeReturningDownloadHeaders() throws Exception {
        assertEquals(400, assertThrows(CustomException.class, () -> service.exportPerson(" ")).getCode());
        assertEquals(400, assertThrows(CustomException.class, () -> service.exportAddress(null)).getCode());
        assertEquals(404, assertThrows(CustomException.class, () -> service.exportPerson("不存在")).getCode());
        assertEquals(404, assertThrows(CustomException.class, () -> service.exportAddress("不存在")).getCode());
        mvc.perform(post("/module/export/person").param("douyinId", " "))
                .andExpect(jsonPath("$.code").value(400)).andExpect(header().doesNotExist("Content-Disposition"));
        mvc.perform(post("/module/export/person"))
                .andExpect(jsonPath("$.code").value(400)).andExpect(header().doesNotExist("Content-Disposition"));
        mvc.perform(post("/module/export/address"))
                .andExpect(jsonPath("$.code").value(400)).andExpect(header().doesNotExist("Content-Disposition"));
        mvc.perform(post("/module/export/address").param("address", "不存在"))
                .andExpect(jsonPath("$.code").value(404)).andExpect(header().doesNotExist("Content-Disposition"));
    }

    @Test void closingArchiveDeletesTemporaryZip() throws Exception {
        account("清理测试", "{}");
        Path path;
        try (var archive = service.exportPerson("清理测试")) {
            path = archive.getPath();
            assertTrue(Files.isRegularFile(path));
        }
        assertFalse(Files.exists(path));
    }

    private void account(String id, String profile) {
        jdbc.update("insert into account(douyin_id,json_string) values(?,?)", id, profile);
    }

    private void follow(String owner, String target, int id) {
        jdbc.update("insert into account_follow_user(id,douyin_id,v_uid,account_name) values(?,?,?,?)", id, owner, target, owner);
    }

    private void fan(String owner, String target, int id) {
        jdbc.update("insert into account_fans_user(id,douyin_id,v_uid,account_name) values(?,?,?,?)", id, owner, target, owner);
    }

    private Map<String, byte[]> unzip(byte[] bytes) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                assertNull(entries.put(entry.getName(), zip.readAllBytes()), "ZIP 内不能出现重名文件");
            }
        }
        return entries;
    }

    private JsonNode tree(Map<String, byte[]> entries, String name) throws Exception {
        assertNotNull(entries.get(name), name);
        return json.readTree(entries.get(name));
    }

    private JsonNode findFile(JsonNode manifest, String source) {
        for (JsonNode file : manifest.path("files")) {
            if (source.equals(file.path("source").asText())) return file;
        }
        fail("缺少附件清单记录: " + source);
        return null;
    }
}
