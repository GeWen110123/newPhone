package com.phone.module.export;

import com.fasterxml.jackson.databind.*;
import com.phone.common.exception.CustomException;
import com.phone.module.domain.export.DataExportRequest;
import com.phone.module.service.export.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real streaming SQL and ZIP bytes, including raw/legacy TikTok identifiers and precise address scope. */
class DataExportBundleTest {
    @TempDir Path temporary;
    private final ObjectMapper json=new ObjectMapper();private Path output;private JdbcTemplate jdbc;private DataExportBundleService bundles;
    @BeforeEach void setup() throws Exception {
        output=Files.createDirectory(temporary.resolve("output"));var database=new JdbcDataSource();
        database.setURL("jdbc:h2:mem:bundle-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("export-schema.sql")).execute(database);jdbc=new JdbcTemplate(database);
        bundles=new DataExportBundleService(new ExportSourceReader(database),json,new DataSourceTransactionManager(database),output.toString());
    }
    @AfterEach void close(){jdbc.execute("shutdown");}
    @Test void oneJsonContainsBothPlatformsAllCommentsPortraitsAndOneHopRelations() throws Exception {
        account("same.user","emulator-5554","{\"nickname\":\"抖音资料😀\"}");account("tiktok:same.user","192.168.0.27:5555","{\"platform\":\"tiktok\",\"nickname\":\"TikTok资料\"}");
        account("friend","emulator-5554","{\"nickname\":\"好友完整资料\"}");account("second-hop","emulator-5554","{\"nickname\":\"不能递归\"}");
        Files.createDirectories(output.resolve("one"));Files.createDirectories(output.resolve("two"));
        Files.write(output.resolve("one/original.mp4"),new byte[]{1,2,3,4});Files.write(output.resolve("two/original.mp4"),new byte[]{5,6,7});
        Files.writeString(output.resolve("comments.json"),"{\"comments\":[{\"text\":\"完整原始评论😀\"}]}");
        video("douyin-video","same.user",null,"/profile/one/original.mp4","emulator-5554");
        video("tiktok:1234567890123456789","tiktok:same.user",null,"/profile/two/original.mp4","192.168.0.27:5555");
        video("friend-video","friend",null,null,"emulator-5554");
        jdbc.update("update video set json_path=? where uid='douyin-video'","/profile/comments.json");
        for(int index=0;index<125;index++)jdbc.update("insert into comment(uid,user_uid,comment_text) values(?,?,?)","douyin-video","commenter","真实评论"+index);
        jdbc.update("insert into ai_persona_profile(douyin_id,status,content) values('same.user','1','已生成画像全文')");
        jdbc.update("insert into ai_persona_profile(douyin_id,status,error_msg) values('friend','2','保留生成失败原因')");
        relation("account_follow_user","same.user","friend");relation("account_fans_user","same.user","friend");relation("account_follow_user","friend","second-hop");
        var archive=run(request("PERSON","same.user"));var document=document(archive);
        assertEquals(1,archive.keySet().stream().filter(name->name.endsWith(".json")).count());
        assertEquals(2,document.path("records").path("video").size());assertEquals(125,document.path("records").path("comment").size());
        assertEquals(3,document.path("records").path("account").size());assertFalse(document.path("records").path("account").toString().contains("不能递归"));
        assertEquals(2,document.path("records").path("ai_persona_profile").size());assertEquals(2,document.path("socialEdges").size());
        for(JsonNode edge:document.path("socialEdges"))assertTrue(edge.path("mutual").asBoolean());
        assertFalse(document.path("collectionTriggered").asBoolean());assertEquals("ONE_HOP_EXISTING_DATA",document.path("relationExpansion").asText());
        assertTrue(document.path("rawJsonArchives").get(0).path("raw").asText().contains("完整原始评论😀"));
        JsonNode first=file(document,"/profile/one/original.mp4"),second=file(document,"/profile/two/original.mp4");
        assertNotEquals(first.path("entry").asText(),second.path("entry").asText());
        assertArrayEquals(new byte[]{1,2,3,4},archive.get(first.path("entry").asText()));assertArrayEquals(new byte[]{5,6,7},archive.get(second.path("entry").asText()));
        assertEquals(64,first.path("sha256").asText().length());
    }
    @Test void addressContainsOnlyItsOwnVideosAndCommentsButIncludesExistingRelatedProfiles() throws Exception {
        account("tiktok:place:SENSO-JI","192.168.0.27:5555","{\"target_type\":\"location\",\"address\":\"SENSO-JI\",\"nickname\":\"\",\"comments\":[{\"content\":\"地点评价\"}]}");
        account("publisher","192.168.0.27:5555","{\"nickname\":\"实际发布者\"}");account("visitor","192.168.0.27:5555","{\"nickname\":\"评论人员\"}");account("friend","emulator-5554","{\"nickname\":\"一层关联账号\"}");
        jdbc.update("insert into address_video(uid,address,douyin_id,dev_id,json_string) values('addr-first','SENSO-JI','publisher','192.168.0.27:5555','{\"likes\":0}')");
        jdbc.update("insert into address_video(uid,address,douyin_id,dev_id) values('addr-second','SENSO-JI','publisher','192.168.0.27:5555')");
        jdbc.update("insert into address_video(uid,address,douyin_id) values('addr-other','别的地址','publisher')");
        video("personal-other","publisher",null,null,"192.168.0.27:5555");
        jdbc.update("insert into comment(uid,user_uid,comment_text) values('addr-first','visitor','目标地址评论')");
        jdbc.update("insert into comment(uid,user_uid,comment_text) values('addr-other','visitor','不能导出其他地址评论')");
        jdbc.update("insert into comment(uid,user_uid,comment_text) values('personal-other','visitor','不能导出个人主页其他评论')");
        jdbc.update("insert into ai_persona_profile(douyin_id,status,content) values('visitor','1','评论人员画像')");relation("account_follow_user","visitor","friend");
        var data=document(run(request("ADDRESS","SENSO-JI")));
        assertEquals("SELECTED_ADDRESSES_ONLY",data.path("videoScope").asText());assertEquals(2,data.path("records").path("address_video").size());
        assertEquals(0,data.path("records").path("video").size());assertEquals(1,data.path("records").path("comment").size());
        assertEquals("目标地址评论",data.path("records").path("comment").get(0).path("comment_text").asText());
        assertEquals(1,data.path("records").path("address_profiles").size());assertTrue(data.path("records").path("address_profiles").toString().contains("地点评价"));
        assertEquals(3,data.path("records").path("account").size());assertEquals(1,data.path("records").path("ai_persona_profile").size());
        assertEquals(1,data.path("records").path("account_follow_user").size());assertFalse(data.toString().contains("不能导出其他地址评论"));
    }
    @Test void allScopeHasNoDisplayPaginationOrThousandRowLimit() throws Exception {
        account("user","emulator-5554","{}");video("v","user",null,null,"emulator-5554");
        var comments=new ArrayList<Object[]>();for(int index=0;index<1301;index++)comments.add(new Object[]{"v","逐条导出"+index});
        jdbc.batchUpdate("insert into comment(uid,comment_text) values(?,?)",comments);
        var request=request("PERSON","user");request.all=true;request.targets=List.of();
        var data=document(run(request));assertEquals(1301,data.path("records").path("comment").size());assertEquals(1301,data.path("recordCounts").path("comment").asInt());
    }
    @Test void aPortraitOnlySelectionDoesNotBundleVideosOrStartAiGeneration() throws Exception {
        account("user","emulator-5554","{}");video("not-selected","user",null,null,"emulator-5554");
        jdbc.update("insert into ai_persona_profile(douyin_id,status,error_msg) values('user','2','已有错误')");
        var request=request("PERSON","user");request.contents=Set.of("AI_PERSONA");
        var archive=run(request);var data=document(archive);assertEquals(Set.of("data.json"),archive.keySet());assertEquals(0,data.path("records").path("video").size());
        assertEquals("2",data.path("records").path("ai_persona_profile").get(0).path("status").asText());
        assertEquals("已有错误",data.path("records").path("ai_persona_profile").get(0).path("error_msg").asText());
    }
    @Test void rawJsonIsEmbeddedImagesAreSeparateAndMissingOrUnsafeSourcesAreReported() throws Exception {
        account("user","emulator-5554","{\"touxiang\":\"/profile/头像.png\",\"avatar\":\"https://example.invalid/avatar.png\"}");
        Files.write(output.resolve("头像.png"),new byte[]{9,8});Files.writeString(output.resolve("原文.json"),"{\"text\":\"原始文本\"}");Files.writeString(temporary.resolve("secret.mp4"),"private");
        video("valid","user",null,"/profile/missing.mp4","emulator-5554");
        jdbc.update("update video set json_path=?,image_path=? where uid='valid'","/profile/原文.json","/profile/../secret.mp4");
        var archive=run(request("PERSON","user"));var data=document(archive);
        assertEquals(1,archive.keySet().stream().filter(name->name.endsWith(".json")).count());
        assertEquals("MISSING",file(data,"/profile/missing.mp4").path("status").asText());
        assertEquals("OUTSIDE_OUTPUT_DIRECTORY",file(data,"/profile/../secret.mp4").path("status").asText());
        assertEquals("EXTERNAL_URL",file(data,"https://example.invalid/avatar.png").path("status").asText());
        assertEquals("INCLUDED",file(data,"/profile/原文.json").path("status").asText());
        assertTrue(file(data,"/profile/头像.png").path("entry").asText().startsWith("images/"));
        assertTrue(archive.keySet().stream().noneMatch(name->name.contains("..")));assertFalse(data.toString().contains("private"));
    }
    @Test void mixedSelectionsCreateOneZipWithoutExpandingAnAddressPublishersOtherVideos() throws Exception {
        account("chosen.person","emulator-5554","{\"nickname\":\"所选人员\"}");
        account("place.publisher","192.168.0.27:5555","{\"nickname\":\"地址发布者\"}");
        account("tiktok:place:SENSO-JI","192.168.0.27:5555","{\"target_type\":\"location\",\"address\":\"SENSO-JI\"}");
        video("chosen-video","chosen.person",null,null,"emulator-5554");
        video("unrelated-personal","place.publisher",null,null,"192.168.0.27:5555");
        jdbc.update("insert into address_video(uid,address,douyin_id) values('chosen-address','SENSO-JI','place.publisher')");
        jdbc.update("insert into address_video(uid,address,douyin_id) values('unrelated-address','OTHER-PLACE','place.publisher')");
        for(String uid:List.of("chosen-video","chosen-address","unrelated-personal","unrelated-address"))
            jdbc.update("insert into comment(uid,user_uid,comment_text) values(?,?,?)",uid,"visitor",uid);
        var request=new DataExportRequest();request.type="MIXED";request.personTargets=List.of("chosen.person");request.addressTargets=List.of("SENSO-JI");
        var archive=run(request);var data=document(archive);var records=data.path("records");
        assertEquals(Set.of("data.json"),archive.keySet());
        assertEquals(1,records.path("video").size());assertEquals("chosen-video",records.path("video").get(0).path("uid").asText());
        assertEquals(1,records.path("address_video").size());assertEquals("chosen-address",records.path("address_video").get(0).path("uid").asText());
        assertEquals(2,records.path("comment").size());assertFalse(records.path("comment").toString().contains("unrelated"));
        assertEquals(1,records.path("address_profiles").size());assertEquals(2,records.path("account").size());
        assertEquals("MIXED",data.path("request").path("type").asText());
        assertEquals("SELECTED_PERSONS_AND_ADDRESSES",data.path("videoScope").asText());
    }
    @Test void mixedScopesValidateTheirActualTypedTargetsInsteadOfTrustingTheDisplayList() {
        var request=new DataExportRequest();request.type="MIXED";request.targets=List.of("display-only");
        assertThrows(CustomException.class,request::normalized);
        request.personTargets=List.of(" user ","user");request.addressTargets=List.of("PLACE");
        var normalized=request.normalized();assertEquals(List.of("user","PLACE"),normalized.targets);assertEquals(List.of("user"),normalized.personTargets);
        request.all=true;assertThrows(CustomException.class,request::normalized);
        request.all=false;request.addressTargets=List.of("bad\ntarget");assertThrows(CustomException.class,request::normalized);
    }
    @Test void unknownOrBlankTargetsAreNotAFalseSuccessfulFullExport() throws Exception {
        assertEquals(400,assertThrows(CustomException.class,()->request("PERSON"," ").normalized()).getCode());
        assertEquals(404,assertThrows(CustomException.class,()->run(request("PERSON","missing"))).getCode());
    }
    private void account(String id,String device,String data){jdbc.update("insert into account(douyin_id,dev_id,json_string) values(?,?,?)",id,device,data);}
    private void video(String uid,String id,String address,String file,String device){jdbc.update("insert into video(uid,douyin_id,address,video_path,dev_id) values(?,?,?,?,?)",uid,id,address,file,device);}
    private void relation(String table,String owner,String other){jdbc.update("insert into "+table+"(douyin_id,v_uid,dev_id,json_string) values(?,?,?,?)",owner,other,"emulator-5554","{\"id\":\""+other+"\"}");}
    private DataExportRequest request(String type,String target){var request=new DataExportRequest();request.type=type;request.targets=List.of(target);return request;}
    private Map<String,byte[]> run(DataExportRequest request) throws Exception {
        Path directory=Files.createTempDirectory(temporary,"job-");Path archive=directory.resolve("result.zip");
        bundles.write(request.normalized(),directory.resolve("work"),archive,new RecordingProgress());
        var entries=new LinkedHashMap<String,byte[]>();try(var zip=new ZipInputStream(Files.newInputStream(archive),StandardCharsets.UTF_8)){
            ZipEntry entry;while((entry=zip.getNextEntry())!=null)entries.put(entry.getName(),zip.readAllBytes());
        }return entries;
    }
    private JsonNode document(Map<String,byte[]> archive) throws Exception {return json.readTree(archive.get("data.json"));}
    private JsonNode file(JsonNode document,String source){for(var item:document.path("files"))if(item.path("source").asText().equals(source))return item;throw new AssertionError(source);}
    static class RecordingProgress implements ExportProgress {
        public void phase(String phase){}public void record(String table,long count){}public void media(long done,long total,long files,long count){assertTrue(done<=total);}
        public void completed(Map<String,Long> counts,long unavailable,long external){}public void checkCancelled(){}
    }
}
