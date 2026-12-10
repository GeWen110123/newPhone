import com.alibaba.fastjson.*;
import com.phone.adb.TikTokIdentity;
import com.phone.module.mapper.*;
import com.phone.module.service.*;
import com.phone.module.service.impl.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Explicit CLI import of a verified TikTok snapshot; does not start Spring Boot or any crawler. */
public class TikTokSnapshotImport {
    static Path source, root, report;
    static String user, key, device;
    static JdbcTemplate jdbc;
    static List<String> rawIds = new ArrayList<>(), uids = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("ROOT"))
                .setLevel(ch.qos.logback.classic.Level.WARN);
        if (args.length != 4) throw new IllegalArgumentException("repo snapshotDirectory deviceCode --check|--apply|--verify");
        Path repo = Path.of(args[0]).toAbsolutePath().normalize();
        source = Path.of(args[1]).toAbsolutePath().normalize();
        device = args[2];
        if (!"192.168.0.27:5555".equals(device)) throw new IllegalArgumentException("This import is restricted to the requested TikTok device");
        boolean apply = args[3].equals("--apply"), verify = args[3].equals("--verify");
        if (!apply && !verify && !args[3].equals("--check")) throw new IllegalArgumentException("Unknown mode");
        JSONObject snapshot = JSON.parseObject(Files.readString(source.resolve("collection.json")));
        user = TikTokIdentity.username(snapshot.getString("username")); key = TikTokIdentity.accountKey(user);
        if (!"yua_mikami".equals(user) || !"tiktok".equals(snapshot.getString("platform"))) throw new IllegalArgumentException("Unexpected snapshot identity");
        JSONArray captured = snapshot.getJSONArray("videos");
        if (captured.size() != 6) throw new IllegalArgumentException("Expected the six verified videos");
        for (Object value : captured) {
            JSONObject video = (JSONObject) value, metadata = video.getJSONObject("metadata");
            String raw = metadata.getString("raw_id"), uid = TikTokIdentity.videoKey(raw);
            if (!uid.equals(video.getString("uid")) || !user.equals(metadata.getString("author")) || uids.contains(uid)) {
                throw new IllegalArgumentException("Video identity mismatch/duplicate");
            }
            rawIds.add(raw); uids.add(uid);
            asset(metadata.getString("screenshot_path"), false);
        }
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource(repo.resolve("src/main/resources/application.yml")));
        var settings = new StandardEnvironment();
        settings.getPropertySources().addLast(new PropertiesPropertySource("project", Objects.requireNonNull(yaml.getObject())));
        String url = settings.getRequiredProperty("spring.datasource.url");
        if (!url.startsWith("jdbc:mysql:")) throw new IllegalArgumentException("Project datasource is not MySQL");
        var ds = new DriverManagerDataSource(url, settings.getRequiredProperty("spring.datasource.username"), settings.getRequiredProperty("spring.datasource.password"));
        jdbc = new JdbcTemplate(ds); jdbc.setQueryTimeout(20);
        root = Path.of(settings.getRequiredProperty("phone.profile")).toAbsolutePath().normalize();
        report = repo.resolve("target/tiktok-import/" + System.currentTimeMillis()); Files.createDirectories(report);
        Map<String, Object> state = state();
        state.put("catalog", jdbc.queryForObject("select database()", String.class));
        state.put("device", jdbc.queryForList("select id, device_code, device_name, app_package, model, system_version, status from device where device_code=?", device));
        state.put("engines", jdbc.queryForList("select table_name, engine from information_schema.tables where table_schema=database() and table_name in ('account','video','comment','device')"));
        state.put("outputRoot", root.toString());
        write("preflight.json", state);
        System.out.println(JSON.toJSONString(state, true));
        if (!apply && !verify) { System.out.println("CHECK_ONLY report=" + report); return; }
        if (verify) { validate(); write("verification.json", state()); System.out.println("VERIFIED report=" + report); return; }
        for (Map<String, Object> row : jdbc.queryForList("select engine from information_schema.tables where table_schema=database() and table_name in ('account','video','comment','device')")) {
            if (!"InnoDB".equalsIgnoreCase(String.valueOf(row.get("engine")))) throw new IllegalStateException("Import requires transactional InnoDB tables");
        }
        if (count("select count(*) from account where douyin_id=?", key) > 1) throw new IllegalStateException("Duplicate target accounts already exist");
        if (count("select count(*) from device where device_code=?", device) > 1) throw new IllegalStateException("Duplicate target devices already exist");
        for (String uid : uids) {
            if (count("select count(*) from video where uid=?", uid) > 1) throw new IllegalStateException("Duplicate target video: " + uid);
            if (count("select count(*) from video where uid=? and (douyin_id<>? or douyin_id is null)", uid, key) != 0) throw new IllegalStateException("Video belongs to a different account");
        }
        write("before.json", backup());
        Map<String, Object> douyinBefore = douyinSnapshot();
        Map<String, Object> profile = new LinkedHashMap<>(snapshot.getJSONObject("profile"));
        profile.put("zhuye", asset((String) profile.get("zhuye"), true));
        List<Map<String, Object>> videos = new ArrayList<>();
        for (Object value : captured) {
            JSONObject row = (JSONObject) value;
            Map<String, Object> video = new LinkedHashMap<>(row.getJSONObject("metadata"));
            video.remove("comments"); video.remove("comments_imported"); video.remove("comments_imported_count");
            video.put("screenshot_path", asset((String) video.get("screenshot_path"), true));
            if (video.get("video_path") != null) throw new IllegalStateException("This snapshot has no verified recordings");
            String checkpoint = (String) video.get("json_path");
            if (checkpoint != null && !checkpoint.isBlank()) {
                JSONObject comments = JSON.parseObject(Files.readString(source.resolve("tiktok").resolve(Path.of(checkpoint).getFileName())));
                if (!comments.getBooleanValue("complete") && comments.getJSONArray("comments").size() != 13) throw new IllegalStateException("Comment sample changed");
                video.put("comments", comments.getJSONArray("comments"));
                video.put("json_path", asset(checkpoint, true));
            }
            videos.add(video);
        }
        Configuration config = new Configuration(new Environment("tiktok-import", new SpringManagedTransactionFactory(), ds));
        config.getTypeAliasRegistry().registerAliases("com.phone.module.domain");
        for (String name : List.of("AccountMapper", "VideoMapper", "CommentMapper")) {
            String resource = "/mapper/module/" + name + ".xml";
            try (var stream = TikTokSnapshotImport.class.getResourceAsStream(resource)) {
                new XMLMapperBuilder(Objects.requireNonNull(stream), config, resource, config.getSqlFragments()).parse();
            }
        }
        var session = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config));
        var accounts = new AccountServiceImpl(); inject(accounts, "accountMapper", session.getMapper(AccountMapper.class));
        var videoService = new VideoServiceImpl(); inject(videoService, "videoMapper", session.getMapper(VideoMapper.class));
        var comments = new CommentServiceImpl(); inject(comments, "commentMapper", session.getMapper(CommentMapper.class));
        var storage = new TikTokStorageService(accounts, videoService, new CommentArchiveService(ds, comments));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds)); tx.setTimeout(120);
        tx.executeWithoutResult(status -> {
            try {
                for (Map<String, Object> video : videos) storage.saveVideo(device, user, video);
                storage.saveAccount(device, user, profile);
                // The shared AccountMapper deliberately does not update dev_id; scope this correction to the TikTok key.
                jdbc.update("update account set dev_id=? where douyin_id=?", device, key);
                if (count("select count(*) from device where device_code=?", device) == 0) {
                    jdbc.update("insert into device(device_code,device_name,app_package,model,system_version,status,create_time) values(?,?,?,?,?,?,now())",
                            device, "TikTok " + device, "com.zhiliaoapp.musically", "SM-S908E", "9", "0");
                } else {
                    jdbc.update("update device set app_package=? where device_code=?", "com.zhiliaoapp.musically", device);
                }
                validate();
                if (!JSON.toJSONString(douyinBefore).equals(JSON.toJSONString(douyinSnapshot()))) throw new IllegalStateException("Unprefixed Douyin records changed");
            } catch (Exception e) { throw new IllegalStateException("TikTok import rolled back", e); }
        });
        validate(); write("after.json", backup()); write("receipt.json", state());
        System.out.println("COMMITTED " + JSON.toJSONString(state()) + " report=" + report);
    }

    static void validate() {
        if (count("select count(*) from account where douyin_id=? and dev_id=?", key, device) != 1) throw new IllegalStateException("Account/device verification failed");
        if (count("select count(*) from video where douyin_id=? and dev_id=?", key, device) != 6
                || count("select count(distinct uid) from video where douyin_id=?", key) != 6) throw new IllegalStateException("Expected six unique videos on the requested device");
        if (count("select count(*) from comment where uid=? and user_douyin=?", uids.get(0), key) != 13) throw new IllegalStateException("Expected thirteen archived comments");
        for (String uid : uids) if (count("select count(*) from video where uid=? and douyin_id=? and dev_id=?", uid, key, device) != 1) throw new IllegalStateException("Video association mismatch");
        if (count("select count(*) from device where device_code=? and app_package=?", device, "com.zhiliaoapp.musically") != 1) throw new IllegalStateException("TikTok device registration verification failed");
    }
    static Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>(); out.put("username", key); out.put("deviceCode", device);
        out.put("accounts", count("select count(*) from account where douyin_id=?", key));
        out.put("videos", count("select count(*) from video where douyin_id=?", key));
        out.put("comments", count("select count(*) from comment where user_douyin=?", key));
        return out;
    }
    static Map<String, Object> backup() {
        return Map.of("accounts", jdbc.queryForList("select * from account where douyin_id=? order by id", key),
                "videos", jdbc.queryForList("select * from video where douyin_id=? order by id", key),
                "comments", jdbc.queryForList("select * from comment where user_douyin=? order by id", key),
                "device", jdbc.queryForList("select * from device where device_code=? order by id", device));
    }
    static Map<String, Object> douyinSnapshot() {
        String marks = String.join(",", Collections.nCopies(rawIds.size(), "?"));
        return Map.of("account", jdbc.queryForList("select * from account where douyin_id=? order by id", user),
                "videos", jdbc.queryForList("select * from video where uid in (" + marks + ") order by id", rawIds.toArray()),
                "comments", jdbc.queryForList("select * from comment where uid in (" + marks + ") order by id", rawIds.toArray()));
    }
    static long count(String sql, Object... args) { return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args)); }
    static void inject(Object owner, String field, Object value) throws Exception {
        var f = owner.getClass().getDeclaredField(field); f.setAccessible(true); f.set(owner, value);
    }
    static String asset(String web, boolean copy) throws Exception {
        if (web == null || web.isBlank()) return web;
        Path file = Path.of(web).getFileName(); Path from = source.resolve("tiktok").resolve(file).normalize();
        if (!from.startsWith(source.resolve("tiktok")) || !Files.isRegularFile(from)) throw new IllegalStateException("Missing snapshot asset: " + file);
        if (copy) {
            Path destination = root.resolve("tiktok").resolve(user).resolve(file).normalize();
            if (!destination.startsWith(root)) throw new IllegalStateException("Asset destination outside configured profile root");
            Files.createDirectories(destination.getParent());
            if (Files.exists(destination)) {
                if (!Arrays.equals(digest(from), digest(destination))) throw new IllegalStateException("Existing asset content differs: " + destination);
            } else Files.copy(from, destination);
        }
        return "/profile/tiktok/" + user + "/" + file;
    }
    static byte[] digest(Path path) throws Exception { return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)); }
    static void write(String file, Object value) throws Exception { Files.writeString(report.resolve(file), JSON.toJSONString(value, true)); }
}
