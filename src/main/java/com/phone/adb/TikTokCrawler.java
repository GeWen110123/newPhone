package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.module.domain.Video;
import com.phone.module.service.TikTokStorageService;
import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.w3c.dom.Element;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.*;

/** 独立 TikTok 采集链路；ADB 操作 + Appium UI 树，不调用任何抖音选择器或风控状态。 */
public class TikTokCrawler implements AutoCloseable {
    private final TikTokDevice device;
    private final String serial;
    private final Path output;
    private final int width;
    private final int height;
    private int traceSequence;
    private int profilesSinceMemoryCheck;
    private final Map<String, Map<String, Object>> commenterProfiles = new HashMap<>();
    private final Set<String> photoIds = new HashSet<>();
    private final Map<String,TikTokProfileStats.Count> worksCounts=new HashMap<>();
    private final Set<String> worksCountLookups=new HashSet<>();

    public record Result(List<Map<String, Object>> videos, boolean complete, String message) {}

    public static TikTokCrawler connect(String serial) throws Exception {
        if ("adb".equalsIgnoreCase(AndroidCollector.setting("TIKTOK_TRANSPORT", "adb"))) {
            if (!AndroidCollector.current().isOnline(serial)) throw new IllegalStateException("TikTok ADB 设备离线: " + serial);
            return new TikTokCrawler(new TikTokDevice.Adb(serial), serial, Path.of(DouyinPathUtils.resolve("tiktok")));
        }
        var driver = new TikTokCollector().connect(serial);
        try { return new TikTokCrawler(driver, serial); }
        catch (Exception e) { driver.quit(); throw e; }
    }

    public TikTokCrawler(AndroidDriver<MobileElement> driver, String serial) throws Exception {
        this(new TikTokDevice.Appium(driver, serial), serial, Path.of(DouyinPathUtils.resolve("tiktok")));
    }

    TikTokCrawler(TikTokDevice device, String serial, Path output) throws Exception {
        this.device = device; this.serial = serial;
        this.output = output;
        TikTokPaths.initialize(output);
        width = device.width(); height = device.height();
    }

    @FunctionalInterface public interface CollectionStep { void run() throws Exception; }
    @FunctionalInterface public interface CollectionRead<T> { T get() throws Exception; }

    public boolean runStep(Map<String,Object> data, String stage, CollectionStep operation) throws Exception {
        try { operation.run(); return true; }
        catch (Exception error) {
            rethrowDeviceFailure(error);
            TikTokCollectionRecovery.record(data,stage,error);
            return false;
        }
    }

    public <T> T readStep(Map<String,Object> data,String stage,CollectionRead<T> operation,T fallback) throws Exception {
        var value=new java.util.concurrent.atomic.AtomicReference<>(fallback);
        runStep(data,stage,()->value.set(Objects.requireNonNullElse(operation.get(),fallback)));
        return value.get();
    }

    private void rethrowDeviceFailure(Exception error) throws Exception {
        if (TikTokCollectionRecovery.mustStop(error)) throw error;
        try { device.currentPackage(); }
        catch (Exception unavailable) {
            if (TikTokCollectionRecovery.mustStop(unavailable)) throw unavailable;
            throw new IllegalStateException("模拟器异常，无法读取当前应用",unavailable);
        }
    }

    public Map<String,Object> accountOrFallback(String username) throws Exception {
        try { return account(username); }
        catch (Exception error) {
            rethrowDeviceFailure(error);
            Map<String,Object> profile=new LinkedHashMap<>();
            profile.put("id",TikTokIdentity.username(username));profile.put("works_count","-1");
            TikTokCollectionRecovery.record(profile,"获取账号资料",error);
            return profile;
        }
    }

    void beginSearch(String expected) throws Exception {
        home();
        // 已在搜索页时直接复用输入框，不能反复返回后误入直播/推荐入口。
        if (!hasSearchField(page())) click(this::searchEntry, "首页搜索入口");
        TikTokUi search = await(this::hasSearchField, "搜索输入框");
        Element field = search.nodes().stream().filter(this::searchField).findFirst().orElseThrow();
        tap(field);
        shell("input", "keyevent", "123");
        List<String> clear = new ArrayList<>(List.of("input", "keyevent"));
        for (int i = 0; i < 64; i++) clear.add("67");
        shell(clear.toArray(String[]::new));
        String input=expected.replace(" ","%s");
        if(!input.matches("[\\p{L}\\p{N}_.%/-]+"))input="'"+input.replace("'","'\\''")+"'";
        shell("input", "text", input);
        await(ui -> ui.nodes().stream().anyMatch(n -> searchField(n)
                && expected.equalsIgnoreCase(TikTokUi.label(n))), "核对搜索词");
        if (!clickOptional(node -> text(node, "Search", "搜索")
                && !"android.widget.EditText".equals(node.getAttribute("class")))) {
            shell("input", "keyevent", "66");
        }
        pause(1200);
    }

    public Map<String, Object> account(String username) throws Exception {
        String expected = TikTokIdentity.username(username);
        beginSearch(expected);
        for (int attempt = 0; attempt < 12; attempt++) {
            TikTokUi ui = page();
            if (confirmedProfile(ui, expected)) return saveProfile(expected, ui);
            // 搜索结果加载后会重排分类，必须按本次页面重新定位并确认 Users 已选中。
            Optional<Element> users = ui.nodes().stream().filter(n -> text(n, "Users", "用户")).findFirst();
            boolean usersSelected = ui.nodes().stream().anyMatch(n -> text(n, "Users", "用户")
                    && "true".equals(n.getAttribute("selected")));
            if (users.isPresent() && !usersSelected) { tap(users.get()); pause(700); continue; }
            Optional<Element> candidate = ui.nodes().stream().filter(n -> {
                String value = TikTokUi.handleLabel(n).replaceFirst("^@", "");
                return expected.equalsIgnoreCase(value) && !"android.widget.EditText".equals(n.getAttribute("class"));
            }).sorted(Comparator.comparingInt(n -> id(n, "spw", "unique_id", "user_unique_id") ? 0 : 1)).findFirst();
            if (candidate.isPresent()) {
                tap(candidate.get());
                pause(500);
                TikTokUi opened=await(p -> confirmedProfile(p,expected) || hasSearchField(p),"目标 TikTok 主页",30000);
                if(confirmedProfile(opened,expected))return saveProfile(expected,opened);
                // Search results can switch from their cached Users layout to fresh Top results after the tap.
                // Re-read the category and exact user row rather than waiting on that obsolete coordinate.
                continue;
            }
            else pause(700);
        }
        throw new IllegalStateException("搜索结果未精确确认 TikTok 用户: " + expected);
    }

    private static boolean confirmedProfile(TikTokUi ui,String username) {
        try { ui.profile(username); return true; } catch (IllegalStateException ignored) { return false; }
    }

    private Map<String, Object> saveProfile(String username, TikTokUi ui) throws Exception {
        ui = readyProfile(username,ui);
        Map<String,Object> profile = ui.profile(username);
        profile.put("zhuye", screenshot(TikTokPaths.profile(output,"zhuye",UUID.randomUUID().toString())));
        // Fixture transports need not supply decodable images; real screenshots do.
        String avatar = avatar(ui, device.screenshot(), "avatar_" + profile.get("id"));
        if (!avatar.isBlank()) profile.put("touxiang", avatar);
        updateWorksCount(username,profile,ui);
        return profile;
    }

    private void updateWorksCount(String username,Map<String,Object> profile,TikTokUi ui) throws Exception {
        long displayed=Long.parseLong(profile.get("works_count").toString());
        long visible=ui.nodes().stream().filter(this::postCover).map(n->n.getAttribute("bounds")).filter(b->!b.isBlank()).distinct().count();
        if(displayed>=visible && Boolean.TRUE.equals(profile.get("works_count_exact"))) {
            saveWorksCount(username,profile,new TikTokProfileStats.Count(displayed,profile.get("works_count_source").toString()));
            return;
        }
        TikTokProfileStats.Count count=worksCounts.get(username);
        if(displayed>=0){profile.put("works_count_estimate",Long.toString(displayed));profile.put("works_count","-1");profile.put("works_count_source","not_verified");}
        profile.put("works_count_exact",false);
        if(ui.has("This account is private","此账号为私密账号","这是私密账号"))return;
        if(count==null && !worksCountLookups.add(username))return;
        if(count==null) {
            try {count=TikTokProfileStats.parse(device.profileHtml(username),username).orElse(null);}
            catch(Exception error) {
                if(error instanceof InterruptedException || Thread.currentThread().isInterrupted())throw error;
                profile.put("works_count_lookup_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));
            }
        }
        if(count!=null && count.value()<visible){profile.put("works_count_lookup_error","公开主页计数小于 App 可见作品数，改用网格核验");count=null;}
        if(count==null && !ui.has("This account is private","此账号为私密账号","这是私密账号"))
            count=TikTokWorksCounter.count(device,username,ui,this::postCover).orElse(null);
        if(count!=null) {
            saveWorksCount(username,profile,count);
        } else profile.put("works_count_exact",false);
    }

    private void saveWorksCount(String username,Map<String,Object> profile,TikTokProfileStats.Count found) {
        boolean capped=found.capped() || found.value()>=TikTokWorksCounter.LIMIT;
        long effective=Math.min(TikTokWorksCounter.LIMIT,found.value());
        if(!found.capped())profile.put("works_count_actual",Long.toString(found.value()));
        profile.put("works_count",Long.toString(effective));profile.put("works_count_source",found.source());
        profile.put("works_count_exact",!capped);profile.put("works_count_capped",capped);
        profile.put("works_count_limit",TikTokWorksCounter.LIMIT);profile.put("works_count_checked_at",java.time.Instant.now().toString());
        worksCounts.put(username,new TikTokProfileStats.Count(effective,found.source(),capped));
        TikTokProgress.reportImportant("已确认账号 "+username+" 作品采集目标="+effective+(capped?"（超过100条，统一按101条处理）":"")+"，来源="+found.source());
    }

    /** A profile may remember its Reposts tab. Never interpret that grid as authored works. */
    private TikTokUi readyProfile(String username,TikTokUi initial) throws Exception {
        TikTokUi ui = initial;
        Optional<Element> posts = ownPostsTab(ui);
        if (posts.isPresent() && !"true".equals(posts.get().getAttribute("selected"))) {
            tap(posts.get());
            ui = await(p -> confirmedProfile(p,username) && ownPostsSelected(p),"切换到目标账号作品",20000);
        }
        int minimum = Math.max(0,Integer.parseInt(AndroidCollector.setting("TIKTOK_PROFILE_SCREENSHOT_WAIT_MS","5000")));
        long started = System.nanoTime();
        long deadline = started + Duration.ofMillis(Math.max(20000,minimum+1000L)).toNanos();
        int stable = 0;
        do {
            checkCancelled();
            if (!ui.username().isBlank() && !TikTokIdentity.username(username).equals(ui.username()))
                throw new IllegalStateException("主页身份发生变化: 目标="+username+"，实际="+ui.username());
            if (!confirmedProfile(ui,username) || !ownPostsSelected(ui)) {
                stable=0;
                Optional<Element> pending=ownPostsTab(ui);
                if (confirmedProfile(ui,username) && pending.isPresent() && !ownPostsSelected(ui)) {
                    tap(pending.get()); started=System.nanoTime();
                }
                pause(500); ui=page(); continue;
            }
            boolean loading = ui.nodes().stream().anyMatch(n -> n.getAttribute("class").contains("ProgressBar")
                    || text(n,"Loading", "Loading...", "加载中", "加载中..."));
            boolean content = ui.has("No videos yet","No posts yet","暂无作品","还没有发布作品",
                    "This account is private","此账号为私密账号","这是私密账号")
                    || ui.nodes().stream().anyMatch(this::postCover);
            stable = !loading && content ? stable+1 : 0;
            if (stable>=2 && System.nanoTime()-started>=Duration.ofMillis(minimum).toNanos()) return ui;
            pause(500); ui = page();
        } while (System.nanoTime()<deadline);
        throw new IllegalStateException("TikTok 主页作品区域持续加载中，未保存空白主页截图: "+username);
    }

    private Optional<Element> ownPostsTab(TikTokUi ui) {
        return ui.nodes().stream().filter(n -> appNode(n) && text(n,"Videos","Posts","作品","视频")
                && ("true".equals(n.getAttribute("clickable")) || n.getAttribute("class").contains("Tab")))
                .findFirst();
    }

    private boolean ownPostsSelected(TikTokUi ui) {
        return ownPostsTab(ui).map(n -> "true".equals(n.getAttribute("selected"))).orElseGet(() ->
                ui.nodes().stream().noneMatch(n -> "true".equals(n.getAttribute("selected"))
                        && text(n,"Reposted videos","Reposts","Liked videos","转发","转发作品","喜欢","赞过")));
    }

    private boolean postCover(Element node) {
        return id(node,"cover","video_cover","post_cover") || isGridCover(node)
                || node.getAttribute("content-desc").matches("(?is).*(?:video|视频|播放).*\\d+.*") && bounds(node)[1]>height/4;
    }

    private void home() throws Exception {
        if (!DeviceProfiles.appPackage(serial).equals(device.currentPackage())) {
            // 不 force-stop，不冷启动；保留登录态和已运行的 TikTok 进程。
            device.activate(DeviceProfiles.appPackage(serial));
            pause(700);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if (!DeviceProfiles.appPackage(serial).equals(device.currentPackage())) {
                device.activate(DeviceProfiles.appPackage(serial)); pause(700); continue;
            }
            TikTokUi ui = page();
            if (ui.nodes().stream().anyMatch(n -> !n.getAttribute("package").isBlank())
                    && ui.nodes().stream().noneMatch(n -> DeviceProfiles.isTikTokPackage(n.getAttribute("package")))) {
                pause(500); continue;
            }
            if (hasSearchField(ui) || ui.nodes().stream().anyMatch(this::searchEntry)) return;
            if (ui.nodes().size() < 12) { pause(500); continue; }
            if (clickOptional(n -> text(n, "Home", "首页"))) { pause(500); continue; }
            back();
        }
        throw new IllegalStateException("TikTok 首页未就绪，请先在蓝叠中打开 TikTok");
    }

    private boolean hasSearchField(TikTokUi ui) {
        return ui.nodes().stream().anyMatch(this::searchField);
    }

    private boolean searchField(Element node) {
        return appNode(node) && "android.widget.EditText".equals(node.getAttribute("class"))
                && bounds(node)[3] > 0 && bounds(node)[3] < height / 4;
    }

    private static boolean appNode(Element node) {
        String app = node.getAttribute("package");
        return app.isBlank() || DeviceProfiles.isTikTokPackage(app);
    }

    private boolean searchEntry(Element node) {
        if (!appNode(node)) return false;
        if (text(node, "Search", "搜索") && !"android.widget.EditText".equals(node.getAttribute("class"))) return true;
        // 当前版本左右图标共用 gk_：左侧是 LIVE，右侧才是搜索，且均无无障碍标签。
        int[] b = bounds(node);
        return id(node, "gk_") && "true".equals(node.getAttribute("clickable"))
                && b[0] >= width * 3 / 4 && b[1] < height / 5;
    }

    public Result videos(String username, String options, Map<String, Object> profile,
                         TikTokStorageService storage) throws Exception {
        Map<String,Object> roundErrors=new LinkedHashMap<>();
        List<Video> previous = readStep(roundErrors,"读取已有作品",()->storage.videos(username),List.of());
        boolean six = options.contains("前六条");
        long works = readStep(roundErrors,"读取作品数量",()->Long.parseLong(String.valueOf(profile.getOrDefault("works_count", "-1"))),-1L);
        int target = six ? (works >= 0 ? (int) Math.min(6, works) : 6)
                : works >= 0 ? (int) Math.min(TikTokWorksCounter.LIMIT, works) : TikTokWorksCounter.LIMIT;
        Map<String, Video> saved = new LinkedHashMap<>();
        for (Video video : previous) saved.put(video.getUid(), video);
        if (target == 0) return new Result(List.of(), true, "TikTok 账号 "+TikTokIdentity.username(username)+" 无公开作品，作品数量为 0，任务已完成");
        if (readStep(roundErrors,"核验已有作品",()->enough(previous, options, target),false)) {
            if(!six && works<0)saveWorksCount(username,profile,new TikTokProfileStats.Count(TikTokWorksCounter.LIMIT,"collected_limit",true));
            return new Result(List.of(), true, "已达到目标条数");
        }
        if (page().has("This account is private", "此账号为私密账号", "这是私密账号")) {
            throw new IllegalStateException("TikTok 账号为私密账号，无法读取作品");
        }
        runStep(roundErrors,"打开首条作品",this::openFirstVideo);
        Set<String> visited = new HashSet<>();
        List<Map<String, Object>> collected = new ArrayList<>();
        int processed=0;
        int configuredBatch = Integer.parseInt(AndroidCollector.setting("TIKTOK_BATCH_MAX_VIDEOS", "0"));
        int batchMax = configuredBatch>0?configuredBatch:Integer.MAX_VALUE;
        int accountMinutes = Integer.parseInt(AndroidCollector.setting("TIKTOK_ACCOUNT_SESSION_MINUTES", "0"));
        long deadline = accountMinutes <= 0 ? Long.MAX_VALUE : System.nanoTime() + Duration.ofMinutes(accountMinutes).toNanos();
        for (long scanned = 0; scanned < Math.max(30L, saved.size() + (long)(target==Integer.MAX_VALUE?batchMax:target)*4) && collected.size() < batchMax && System.nanoTime() < deadline; scanned++) {
            TikTokUi ui = readStep(roundErrors,"加载作品页面",()->await(p -> !p.byId("dro", "like_count", "cn1", "comment_count").isBlank()
                    || p.nodes().stream().anyMatch(n -> !TikTokUi.videoId(TikTokUi.label(n)).isEmpty())
                    || confirmedProfile(p,username) && ownPostsSelected(p), "作品数据加载"),nullPage());
            if(confirmedProfile(ui,username) && ownPostsSelected(ui)) {
                worksCounts.remove(username);worksCountLookups.remove(username);
                Map<String,Object> refreshed=readStep(roundErrors,"刷新账号资料",()->saveProfile(username,ui),profile);
                try{profile.putAll(refreshed);}catch(UnsupportedOperationException ignored){ }
                runStep(roundErrors,"保存刷新后的账号资料",()->storage.saveAccount(serial,username,refreshed));
                long confirmed=Long.parseLong(refreshed.get("works_count").toString());
                int confirmedTarget=confirmed<0?(six?6:TikTokWorksCounter.LIMIT):(int)Math.min(six?6:TikTokWorksCounter.LIMIT,confirmed);
                boolean complete=readStep(roundErrors,"核验主页作品结果",()->enough(storage.videos(username),options,confirmedTarget),false);
                return new Result(collected,complete,complete?"已返回目标主页并核验作品总数，目标作品已采集完成":"已返回目标主页，但尚未核验全部作品已完成");
            }
            VideoIdentity identity=readStep(roundErrors,"读取当前作品",this::currentVideo,
                    new VideoIdentity(TikTokIdentity.localVideoId(),"","",ui.photoPost(),"作品页面读取失败，使用本地采集编号"));
            String rawId = identity.id();
            if (!visited.add(rawId)) break;
            String key = TikTokIdentity.videoKey(rawId);
            Video old = saved.get(key);
            if (old != null && readStep(roundErrors,"核验历史作品",()->TikTokStorageService.complete(old, options),false)) {
                if (six && visited.size() >= target) break;
                runStep(roundErrors,"切换下一条作品",this::next); continue;
            }
            // 累计六条封顶；已满时只补采这六条，不再新增第七条。
            if (six && old == null && saved.size() >= target) {
                if (visited.size() >= target) break;
                runStep(roundErrors,"切换下一条作品",this::next); continue;
            }
            Map<String, Object> video = metadata(ui);
            identityMetadata(video,identity);
            if(roundErrors.containsKey("collection_errors")) {
                video.put("collection_errors",new LinkedHashMap<>((Map<?,?>)roundErrors.get("collection_errors")));
                video.put("collection_has_errors",true);
            }
            if (photoIds.contains(rawId) || ui.photoPost()) video.put("media_type", "photo");
            video.put("raw_id", rawId); video.put("uid", key);
            video.put("author", TikTokIdentity.username(username));
            video.put("video_index", old == null ? saved.size() + 1 : old.getVideoIndex());
            video.put("timestamp", java.time.Instant.now().toString());
            runStep(video,"保存作品截图",()->video.put("screenshot_path", screenshot(TikTokPaths.screenshot(output,((Number)video.get("video_index")).intValue(),System.currentTimeMillis()))));
            if (options.contains("视频") && (old == null || !readStep(video,"核验历史录屏",()->TikTokStorageService.complete(old, "视频"),false))) {
                runStep(video,"录制当前作品",()->record(video, rawId));
            }
            if (options.contains("评论") && (old == null || !readStep(video,"核验历史评论",()->TikTokStorageService.complete(old, "评论"),false))) {
                // 录屏先落库，评论继续在本次任务内完整获取；不读取跨轮次评论断点。
                if (Boolean.TRUE.equals(video.get("recording_complete"))) runStep(video,"保存录屏进度",()->storage.saveVideo(serial, username, video));
                if(!runStep(video,"采集当前作品评论",()->collectComments(video, rawId, storage, username))) {
                    video.put("comment_collection_finished",true);video.put("comments_complete",false);
                }
            }
            video.put("collection_finished",true);
            runStep(video,"保存当前作品",()->storage.saveVideo(serial, username, video));
            runStep(video,"保存本地采集结果",()->captureSnapshot(video));
            processed++;
            JSONObject priorMetadata = readStep(video,"读取历史作品元数据",()->old == null || old.getJsonString() == null ? new JSONObject() : JSON.parseObject(old.getJsonString()),new JSONObject());
            long priorComments = priorMetadata.getLongValue("comments_imported_count");
            if (old != null && old.getContent() != null && old.getContent().startsWith("[")) {
                priorComments = Math.max(priorComments, readStep(video,"读取历史评论",()->JSON.parseArray(old.getContent()).size(),0));
            }
            int capturedComments = video.get("comments") instanceof List<?> rows ? rows.size() : 0;
            boolean progress = old == null || Boolean.TRUE.equals(video.get("recording_complete"))
                    || capturedComments > priorComments
                    || Boolean.TRUE.equals(video.get("comments_complete")) && !priorMetadata.getBooleanValue("comments_complete");
            if (progress) collected.add(video);
            List<Video> current = readStep(video,"读取本轮保存结果",()->storage.videos(username),new ArrayList<>(saved.values()));
            saved.clear(); for (Video row : current) saved.put(row.getUid(), row);
            if (readStep(video,"核验本轮作品",()->enough(current, options, target),false)) {
                if(!six && works<0)saveWorksCount(username,profile,new TikTokProfileStats.Count(TikTokWorksCounter.LIMIT,"collected_limit",true));
                return new Result(collected, true, "目标作品已处理；评论按每个视频本次实际结果保存，不再补采");
            }
            // 前六条中评论未完成也只能补采这六条，不能继续进入第七条或推荐流。
            if (visited.size() >= target) break;
            if (options.contains("评论") && device instanceof TikTokDevice.Adb
                    && (Boolean.TRUE.equals(video.get("requires_device_reset")) || readStep(video,"检查模拟器内存",this::commentMemoryExceeded,false)))
                runStep(video,"恢复后定位下一条作品",()->restartAtNextVideo(username, visited.size()));
            else {
                TikTokProgress.reportImportant("视频 "+rawId+" 本次步骤已执行，正在切换下一条作品");
                runStep(video,"切换下一条作品",this::next);
            }
        }
        return new Result(collected, false, "本轮已处理 " + processed + " 条，成功内容和失败原因按实际结果保存，尚未核验全部数据完整");
    }

    private Path capturePath(String rawId) {
        return output.resolve("videosDir").resolve("capture_"+TikTokIdentity.videoKey(rawId).substring(7)+".json");
    }

    void captureSnapshot(Map<String,Object> video) throws Exception {
        Path file=capturePath(video.get("raw_id").toString());
        video.put("capture_snapshot_path",DouyinPathUtils.webPath(file.toString()));
        Files.writeString(file,JSON.toJSONString(video,true));
    }

    private static TikTokUi nullPage(){return new TikTokUi("<hierarchy/>");}

    private static boolean enough(List<Video> saved, String options, int target) {
        return target != Integer.MAX_VALUE && saved.stream().filter(v -> TikTokStorageService.complete(v, options))
                .map(Video::getUid).distinct().count() >= target;
    }

    Map<String, Object> metadata(TikTokUi ui) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("platform", "tiktok");
        map.put("likes_count", numberOrUnknown(ui.byId("dro", "like_count")));
        map.put("comments_count", numberOrUnknown(ui.byId("cn1", "comment_count")));
        map.put("collect_count", numberOrUnknown(ui.byId("f15", "collect_count")));
        map.put("share_count", numberOrUnknown(ui.byId("op1", "share_count")));
        map.put("descCon", ui.byId("desc", "video_desc", "description"));
        return map;
    }

    private static String numberOrUnknown(String value) { return Long.toString(TikTokUi.number(value)); }

    void record(Map<String, Object> metadata, String id) throws Exception {
        new TikTokRecorder(device, serial, output).record(metadata, id);
    }

    record VideoIdentity(String id,String author,String link,boolean photo,String identificationError) {
        VideoIdentity(String id,String author,String link,boolean photo){this(id,author,link,photo,"");}
    }
    VideoIdentity currentVideo() throws Exception {
        String source = device.source();
        String visible = TikTokUi.videoId(source);
        if (!visible.isEmpty()) {
            return videoIdentity(source);
        }
        Map<String,Object> errors=new LinkedHashMap<>();
        VideoIdentity identity=null;
        String link="";
        try {
            String previousClipboard = clipboard();
            click(n -> n.getAttribute("content-desc").matches("(?is).*(?:分享视频|分享图片|分享作品|Share (?:video|photo|post)).*"), "作品分享入口");
            click(n -> text(n, "Copy link", "复制链接"), "复制作品链接");
            for (int i = 0; i < 8; i++) {
                pause(300); link = clipboard();
                if (!link.isBlank() && !link.equals(previousClipboard)) break;
            }
            if (link.isBlank() || link.equals(previousClipboard)) {
                throw new IllegalStateException("复制链接未更新，不沿用上一条作品 ID，改用本地采集编号");
            }
            closeSharePanel();
            String canonical;
            try {
                canonical = TikTokUi.videoId(link).isEmpty() ? device.resolveShareLink(link) : link;
            } catch(Exception error) {
                if(TikTokCollectionRecovery.mustStop(error))throw error;
                throw new IllegalStateException("确认作品 ID 失败：TikTok 分享短链接解析异常（模拟器设备网络）："+error.getMessage(),error);
            }
            identity=videoIdentity(canonical);
        } catch (Exception error) {
            rethrowDeviceFailure(error);
            TikTokCollectionRecovery.record(errors,"读取作品链接和 ID",error);
        } finally {
            runStep(errors,"关闭分享面板",this::closeSharePanel);
        }
        String warning=Objects.toString(errors.get("collection_errors"),"");
        if(identity!=null)return new VideoIdentity(identity.id(),identity.author(),identity.link(),identity.photo(),warning);
        boolean photo=new TikTokUi(source).photoPost();
        String local=TikTokIdentity.localVideoId();if(photo)photoIds.add(local);
        TikTokProgress.reportImportant("未读取到平台作品 ID，使用本地采集编号 "+local+"，继续当前作品");
        return new VideoIdentity(local,"",link,photo,warning);
    }

    private VideoIdentity videoIdentity(String text) {
        String id=TikTokUi.videoId(text);
        if(id.isEmpty())throw new IllegalStateException("当前内容未提供平台作品 ID，改用本地采集编号");
        Matcher owner=Pattern.compile("/@([A-Za-z0-9_.]{1,24})/(?:video|photo)/",Pattern.CASE_INSENSITIVE).matcher(text);
        String author=owner.find()?TikTokIdentity.username(owner.group(1)):"";
        Matcher link=Pattern.compile("https?://(?:[A-Za-z0-9-]+\\.)*tiktok\\.com/[^\\s<>\"']+",Pattern.CASE_INSENSITIVE).matcher(text);
        String url=link.find()?link.group():"";
        boolean photo=Pattern.compile("/photo/"+id,Pattern.CASE_INSENSITIVE).matcher(text).find();
        if(photo)photoIds.add(id);
        return new VideoIdentity(id,author,url,photo);
    }

    void identityMetadata(Map<String,Object> video,VideoIdentity identity) {
        boolean local=identity.id().startsWith("local-");
        video.put("video_id_source",local?"local_capture":"platform");
        video.put("platform_video_id",local?"":identity.id());
        video.put("share_url",identity.link());video.put("source_author",identity.author());
        video.put("capture_snapshot_path",DouyinPathUtils.webPath(capturePath(identity.id()).toString()));
        if(!identity.identificationError().isBlank()) {
            video.put("video_id_error",identity.identificationError());video.put("collection_has_errors",true);
        }
    }

    Map<String,Object> publisher(String author) throws Exception {
        click(n->n.getAttribute("content-desc").matches("(?is).*(?: profile|的主页)$"),"作品发布者主页");
        try {
            TikTokUi opened=await(p->author.isBlank()?!p.username().isBlank():confirmedProfile(p,author),"读取作品发布者",30000);
            String actual=author.isBlank()?opened.username():author;
            TikTokUi ui=readyProfile(actual,opened);
            Map<String,Object> info=ui.profile(actual);
            info.put("zhuye",screenshot(TikTokPaths.profile(output,"zhuye",UUID.randomUUID().toString())));
            String avatar=avatar(ui,device.screenshot(),"avatar_"+author);if(!avatar.isBlank())info.put("touxiang",avatar);
            return info;
        }finally{back();await(TikTokUi::videoPage,"返回地点作品",15000);}
    }

    public Result location(String query,String options,TikTokStorageService storage) throws Exception {
        return new TikTokLocationCrawler(this,device,serial,output).crawl(query,options,storage);
    }

    private void closeSharePanel() throws Exception {
        TikTokUi ui=page();
        if(sharePanel(ui)) {pause(300);ui=page();}
        if(sharePanel(ui)) {
            Element close=ui.nodes().stream().filter(n->"true".equals(n.getAttribute("clickable"))
                    && bounds(n)[0]>width*4/5 && (id(n,"hsg","share_close","close_btn") || text(n,"Close","关闭")))
                    .findFirst().orElseThrow(()->new IllegalStateException("未识别 TikTok 分享面板关闭按钮，停止以免误操作"));
            tap(close);
        }
        await(TikTokUi::videoPage,"关闭分享面板并返回当前视频",10000);
    }

    private static boolean sharePanel(TikTokUi ui) {return ui.has("Copy link","复制链接","Send to","发送给");}

    private String clipboard() {
        String result = device.shell("am", "broadcast", "-n",
                "io.appium.settings/.receivers.ClipboardReceiver", "-a", "io.appium.settings.clipboard.get");
        Matcher data = Pattern.compile("data=\"([^\"]*)\"", Pattern.DOTALL).matcher(result);
        if (!data.find()) throw new IllegalStateException("无法读取剪贴板，请确认 Appium Settings 已安装");
        return new String(Base64.getMimeDecoder().decode(data.group(1)), java.nio.charset.StandardCharsets.UTF_8);
    }

    void collectComments(Map<String, Object> video, String rawId, TikTokStorageService storage, String username) throws Exception {
        Path resultFile = TikTokPaths.comments(output,serial,rawId);
        Map<String, Map<String, Object>> comments = new LinkedHashMap<>();
        long expected = Long.parseLong(String.valueOf(video.get("comments_count")));
        boolean complete = expected == 0, fatal = false;
        int configured = Integer.parseInt(AndroidCollector.setting("TIKTOK_COMMENT_LIMIT", "2000"));
        int limit = configured <= 0 || configured > 2000 ? 2000 : configured;
        int minutes = Integer.parseInt(AndroidCollector.setting("TIKTOK_COMMENT_SESSION_MINUTES", "0"));
        long deadline = minutes <= 0 ? Long.MAX_VALUE : System.nanoTime() + Duration.ofMinutes(minutes).toNanos();
        boolean profilesEnabled = Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_COMMENT_PROFILE_ENABLED", "true"));
        String reason = complete ? "zero_comments" : "stalled";
        Set<String> expanded = new HashSet<>();
        long lastFlush = 0, lastRowsAt = System.nanoTime();
        try {
            if (!complete) {
                click(TikTokCrawler::commentEntry, "评论入口");
                awaitCommentsContent();
                int stalls = 0;
                String lastViewport = "";
                while (comments.size() < limit && System.nanoTime() < deadline && stalls < 8) {
                    TikTokUi ui = page();
                    if (!commentPanel(ui)) throw new IllegalStateException("已离开评论区");
                    if (commentsDisabled(ui)) {
                        complete=true; reason="comments_disabled"; video.put("comments_disabled",true); break;
                    }
                    List<Map<String, Object>> visible = parseComments(ui);
                    if (visible.isEmpty() && !commentsEnd(ui)) {
                        if (System.nanoTime()-lastRowsAt > Duration.ofSeconds(60).toNanos()) throw new IllegalStateException("评论内容持续加载中");
                        pause(500); continue;
                    }
                    if (!visible.isEmpty()) lastRowsAt = System.nanoTime();
                    int before = comments.size();
                    String viewport = visible.stream().map(TikTokCrawler::commentKey).reduce("", (a,b)->a+"|"+b);
                    boolean profileUpdated = false;
                    for (Map<String,Object> row : visible) {
                        String key = commentKey(row);
                        if (comments.size() >= limit && !comments.containsKey(key)) continue;
                        Map<String,Object> captured = comments.computeIfAbsent(key, unused->row);
                        if(captured.containsKey("media_type") && !Boolean.TRUE.equals(captured.get("media_attempted"))) {
                            captured.put("media_attempted",true);
                            try {captureCommentImage(captured);}
                            catch(Exception error) {if(fatalCommentError(error))throw error;captured.put("media_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));}
                        }
                        if (Boolean.TRUE.equals(captured.get("profile_attempted"))) continue;
                        captured.put("profile_attempted", true);
                        try { enrichCommenter(captured); }
                        catch (Exception error) {
                            if (fatalCommentError(error)) throw error;
                            captured.put("profile_error", Objects.toString(error.getMessage(),error.getClass().getSimpleName()));
                        }
                        profileUpdated = profilesEnabled;
                        if (System.nanoTime()-lastFlush >= Duration.ofSeconds(30).toNanos()) {
                            commentMetadata(video,resultFile,comments,false,"in_progress",limit,profilesEnabled);
                            runStep(video,"保存评论采集进度",()->{
                                if(video.containsKey("place_key"))storage.saveLocationVideo(serial,video.get("place_key").toString(),video);
                                else storage.saveVideo(serial,username,video);
                            });
                            lastFlush = System.nanoTime();
                        }
                        if (profileUpdated) break;
                    }
                    if (expected >= 0 && comments.size() >= expected) { complete=true; reason="badge_count"; break; }
                    if (commentsEnd(ui)) { complete=true; reason="visible_end"; break; }
                    if (comments.size() >= limit) { complete=limit==2000; reason=complete?"policy_limit_2000":"sample_limit"; break; }
                    if (profilesSinceMemoryCheck >= 10) {
                        profilesSinceMemoryCheck=0;
                        if (commentMemoryExceeded()) {
                            reason="device_memory_pressure"; video.put("requires_device_reset",true); break;
                        }
                    }
                    if (profileUpdated) { stalls=0; continue; }
                    stalls=viewport.equals(lastViewport)&&comments.size()==before?stalls+1:0;
                    lastViewport=viewport;
                    if (expandReply(page(),expanded)) { pause(350); continue; }
                    boolean atEnd=ui.nodes().stream().anyMatch(n->id(n,"n6r")&&"false".equals(n.getAttribute("can-scroll-forward")));
                    if (stalls>=3 && atEnd && !visible.isEmpty() && (expected<0 || comments.size()>=expected)) {
                        complete=true; reason="accessibility_visible_end"; break;
                    }
                    shell("input","swipe",Integer.toString(width/2),Integer.toString(height*88/100),Integer.toString(width/2),Integer.toString(height*42/100),"750");
                    pause(500);
                }
                if (!complete && System.nanoTime()>=deadline) reason="time_budget";
            }
        } catch (Exception error) {
            fatal=fatalCommentError(error);
            reason=fatal?"interrupted":"error";
            video.put("comments_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));
            video.put("requires_device_reset",true);
            if (fatal) throw error;
        } finally {
            if(!fatal && (!complete || profilesEnabled && missingProfiles(comments)>0)) {
                try {
                    Path diagnostic=TikTokPaths.area(output,"videosDir").resolve("failures");Files.createDirectories(diagnostic);
                    Files.writeString(diagnostic.resolve(rawId+"_comments.xml"),device.source());
                    Files.write(diagnostic.resolve(rawId+"_comments.png"),device.screenshot());
                } catch(Exception error) {video.put("comments_diagnostic_error",Objects.toString(error.getMessage(),error.getClass().getSimpleName()));}
            }
            if (!fatal) {
                try { closeComments(); }
                catch (Exception error) {
                    if (fatalCommentError(error)) throw error;
                    video.put("requires_device_reset",true);
                    video.put("comments_close_error",Objects.toString(error.getMessage(),"close_failed"));
                }
            }
            writeCommentsResult(resultFile,comments,complete,reason,expected);
            video.put("comment_collection_finished",true);
            commentMetadata(video,resultFile,comments,complete,reason,limit,profilesEnabled);
            System.out.printf("[tiktok-comments-finished] video=%s complete=%s reason=%s%n",rawId,complete,reason);
            TikTokProgress.reportImportant("视频 "+rawId+"：本次评论采集结束，原因="+reason+"；后续不再补采此视频");
        }
    }

    private boolean commentMemoryExceeded() {
        int maximum=Integer.parseInt(AndroidCollector.setting("TIKTOK_COMMENT_MAX_HEAP_MB","300"));
        if (maximum<=0 || !(device instanceof TikTokDevice.Adb)) return false;
        for (String line : device.shell("dumpsys","meminfo",DeviceProfiles.appPackage(serial)).split("\\R")) {
            if (!line.trim().startsWith("Dalvik Heap")) continue;
            String[] values=line.trim().split("\\s+");
            if (values.length>=9) {
                long allocated=Long.parseLong(values[7]);
                if (allocated>=maximum*1024L) {
                    System.out.printf("[tiktok-memory] allocatedKB=%d limitMB=%d ending this comment pass; next video only%n",allocated,maximum);
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean fatalCommentError(Exception error) {
        return TikTokCollectionRecovery.mustStop(error);
    }

    private static void commentMetadata(Map<String, Object> video, Path resultFile, Map<String, Map<String, Object>> comments,
                                        boolean complete, String reason, int limit, boolean profilesEnabled) {
        video.put("comments", new ArrayList<>(comments.values()));
        video.put("comments_requested", true); video.put("comments_complete", complete);
        video.put("comments_end_reason", reason); video.put("comment_limit", limit);
        video.put("comment_profiles_enabled", profilesEnabled);
        video.put("comment_profiles_complete", !profilesEnabled || missingProfiles(comments) == 0);
        video.put("comment_profiles_collected", comments.values().stream().filter(c -> c.get("user_uid") != null && !c.get("user_uid").toString().isBlank()).count());
        video.put("json_path", Boolean.TRUE.equals(video.get("comment_collection_finished")) ? DouyinPathUtils.webPath(resultFile.toString()) : "");
    }

    private static long missingProfiles(Map<String, Map<String, Object>> comments) {
        return comments.values().stream().filter(row -> row.get("user_uid") == null || row.get("user_uid").toString().isBlank()).count();
    }

    private boolean expandReply(TikTokUi ui, Set<String> expanded) throws Exception {
        String context = "";
        for (Element node : ui.nodes()) {
            if(id(node,"title","user_name","nickname","comment_user_name"))context=TikTokUi.label(node);
            if (id(node, "d0g", "comment_text", "comment_content")) context = TikTokUi.label(node);
            String label = TikTokUi.label(node);
            if (!label.matches("(?i)^View\\s+\\d+\\s+(?:more\\s+)?repl(?:y|ies)$")
                    && !label.matches("(?:查看|展开).{0,12}\\d+.{0,6}回复")) continue;
            String key = context + "|" + label;
            if (expanded.add(key)) { tap(node); return true; }
        }
        return false;
    }

    private void enrichCommenter(Map<String, Object> row) throws Exception {
        if (!Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_COMMENT_PROFILE_ENABLED", "true"))) return;
        String nickname = row.get("nickname").toString();
        Map<String, Object> cached = commenterProfiles.get(nickname);
        if (cached != null) { row.putAll(cached); return; }
        TikTokUi ui = page();
        Element author=ui.nodes().stream().filter(n->id(n,"title","user_name","nickname","comment_user_name")
                && nickname.equals(TikTokUi.label(n))).findFirst().orElse(null);
        if (author == null) return;
        tap(author); pause(500);
        try {
            TikTokUi profileUi = await(p -> !p.username().isBlank() && p.count("Followers", "粉丝") >= 0, "评论者主页", 30000);
            profileUi = readyProfile(profileUi.username(),profileUi);
            Map<String, Object> profile = profileUi.profile(profileUi.username());
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("user_uid", TikTokIdentity.accountKey(profile.get("id").toString()));
            fields.put("nickname", nickname);
            for (String field : List.of("signature", "fans_count", "follow_count", "likes_count", "works_count")) fields.put(field, profile.get(field));
            fields.put("zhuye", screenshot(TikTokPaths.profile(output,"zhuye",UUID.randomUUID().toString())));
            String avatar = avatar(profileUi, device.screenshot(), "avatar_" + profile.get("id"));
            if (!avatar.isBlank()) fields.put("touxiang", avatar);
            fields.put("profile_text", JSON.toJSONString(profile));
            fields.put("profile_visited", true);
            fields.put("platform", "tiktok");
            row.putAll(fields); commenterProfiles.put(nickname, fields);
            profilesSinceMemoryCheck++;
        } catch (Exception failure) {
            Path diagnostics = TikTokPaths.area(output,"videosDir").resolve("failures"); Files.createDirectories(diagnostics);
            String stamp = Long.toString(System.currentTimeMillis());
            try {
                Files.writeString(diagnostics.resolve(stamp + "_commenter.xml"), device.source());
                Files.write(diagnostics.resolve(stamp + "_commenter.png"), device.screenshot());
                Files.writeString(diagnostics.resolve(stamp + "_comment.json"), JSON.toJSONString(row, true));
            } catch (Exception evidence) { failure.addSuppressed(evidence); }
            throw failure;
        } finally {
            returnToComments();
        }
    }

    private void returnToComments() throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            TikTokUi ui = page();
            if (commentPanel(ui)) return;
            if (ui.nodes().stream().anyMatch(TikTokCrawler::commentEntry)) {
                click(TikTokCrawler::commentEntry, "返回作品后重新打开评论");
                await(TikTokCrawler::commentPanel, "返回评论区", 30000); return;
            }
            back();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            do {
                ui = page();
                if (commentPanel(ui)) return;
                if (ui.nodes().stream().anyMatch(TikTokCrawler::commentEntry)) break;
                pause(500);
            } while (System.nanoTime() < deadline);
        }
        throw new IllegalStateException("评论者主页返回后未恢复原评论区，本次未完整");
    }

    private static boolean commentEntry(Element n) {
        return id(n, "cqm") || n.getAttribute("content-desc").matches("(?is).*(?:添加评论|Read or add comments).*");
    }

    private static boolean commentsEnd(TikTokUi ui) {
        return commentsDisabled(ui) || ui.has("No more comments", "没有更多评论", "暂时没有更多了", "No comments yet", "Be the first to comment", "暂无评论", "还没有评论");
    }

    private static boolean commentsDisabled(TikTokUi ui) {
        return ui.nodes().stream().filter(n -> !id(n,"desc","video_desc","description","d0g","comment_text","comment_content"))
                .map(TikTokUi::label).map(value -> value.replaceAll("\\s+"," ").replaceAll("[.!。！]+$","").trim())
                .anyMatch(value -> Set.of("this creator turned off comments","comments are turned off","comments are disabled",
                        "作者已关闭评论","该作者已关闭评论","该用户已关闭评论","评论已关闭").contains(value.toLowerCase(Locale.ROOT)));
    }

    private void awaitCommentsContent() throws Exception {
        await(p -> !parseComments(p).isEmpty() || commentsEnd(p), "评论内容加载", 60000);
    }

    private void closeComments() throws Exception {
        TikTokUi ui = page();
        if (!commentPanel(ui)) return;
        Optional<Element> close = ui.nodes().stream().filter(n -> id(n, "aur") && "true".equals(n.getAttribute("clickable")))
                .filter(n -> bounds(n)[0] > width * 9 / 10).findFirst();
        if (close.isPresent()) { tap(close.get()); pause(400); }
        else back();
        await(p -> !commentPanel(p), "关闭评论面板", 15000);
    }

    private static boolean commentPanel(TikTokUi ui) {
        return ui.nodes().stream().anyMatch(n -> id(n, "n6r") || text(n, "Reply", "回复", "Comments", "评论"))
                || !parseComments(ui).isEmpty()
                || commentsEnd(ui);
    }

    private void openFirstVideo() throws Exception {
        String override=AndroidCollector.setting("TIKTOK_FIRST_VIDEO_ID","");
        Predicate<Element> cover=n->!override.isBlank()?id(n,override):postCover(n);
        TikTokUi ui=await(p->ownPostsSelected(p) && p.nodes().stream().anyMatch(cover),"主页第一条作品");
        Element first=ui.nodes().stream().filter(cover)
                .sorted(Comparator.comparingInt((Element n)->bounds(n)[1]).thenComparingInt(n->bounds(n)[0])).findFirst().orElseThrow();
        tap(first); pause(400);
    }

    private void restartAtNextVideo(String username,int processed) throws Exception {
        System.out.printf("[tiktok-memory] recycling between videos; processed=%d; no completed comment pass will reopen%n",processed);
        TikTokProgress.reportImportant("前 "+processed+" 条视频已保存，因内存保护或页面异常重启 TikTok；正在定位下一条，已结束视频的评论不会补采");
        device.resetUi();
        shell("am","force-stop",DeviceProfiles.appPackage(serial));
        device.activate(DeviceProfiles.appPackage(serial)); pause(30000);
        account(username); openFirstVideo();
        for(int i=0;i<processed;i++) {
            await(p->!p.byId("cn1","comment_count").isBlank(),"下一作品加载",30000);
            next();
        }
        profilesSinceMemoryCheck=0;
    }

    public static List<Map<String, Object>> parseComments(TikTokUi ui) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<Element,Map<String,Object>> containers=new IdentityHashMap<>();
        String bodyId = AndroidCollector.setting("TIKTOK_COMMENT_TEXT_ID", "comment_text");
        for (Element node : ui.nodes()) {
            boolean image=id(node,"cnt","comment_image","comment_gif") && "android.widget.ImageView".equals(node.getAttribute("class"));
            if (!image && (!id(node, bodyId, "comment_content", "d0g") || TikTokUi.label(node).isBlank())) continue;
            org.w3c.dom.Node container = node.getParentNode();
            if(image)for(int depth=0;depth<3 && container instanceof Element candidate;depth++) {
                boolean author=false;var descendants=candidate.getElementsByTagName("*");
                for(int i=0;i<descendants.getLength();i++)if(id((Element)descendants.item(i),"title","user_name","nickname","comment_user_name")){author=true;break;}
                if(author)break;container=container.getParentNode();
            }
            if (!(container instanceof Element parent)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("text", image?"[图片/动图评论]":TikTokUi.label(node)); row.put("nickname", ""); row.put("time", ""); row.put("replyTo", "");
            if(image){row.put("media_type","image_or_gif");row.put("media_bounds",bounds(node));}
            var children = parent.getElementsByTagName("*");
            for (int i = 0; i < children.getLength(); i++) {
                Element child = (Element) children.item(i);
                if (id(child, "user_name", "nickname", "comment_user_name", "title")) row.put("nickname", TikTokUi.label(child));
                if (id(child, "time", "comment_time", "cqa")) row.put("time", TikTokUi.label(child));
                if (id(child, "reply_to")) row.put("replyTo", TikTokUi.label(child));
            }
            // The last visible row can be clipped above its time label. Read it on the next
            // viewport instead of creating one identity with no time and a second with time.
            if (!row.get("nickname").toString().isBlank()
                    && !((image || id(node, "d0g")) && row.get("time").toString().isBlank())) {
                Map<String,Object> previous=containers.get(parent);
                if(previous==null){containers.put(parent,row);rows.add(row);}
                else if(image){previous.put("media_type",row.get("media_type"));previous.put("media_bounds",row.get("media_bounds"));}
                else previous.put("text",row.get("text"));
            }
        }
        if (!rows.isEmpty()) return rows;
        // TikTok 正式版资源 ID 会混淆；以每条评论的“回复”入口与时间文本识别最小行容器。
        Set<String> seen = new HashSet<>();
        for (Element anchor : ui.nodes()) {
            if (!text(anchor, "Reply", "回复")) continue;
            org.w3c.dom.Node ancestor = anchor.getParentNode();
            for (int depth = 0; depth < 4 && ancestor instanceof Element container; depth++, ancestor = ancestor.getParentNode()) {
                var descendants = container.getElementsByTagName("*");
                List<String> labels = new ArrayList<>();
                String time = "";
                for (int i = 0; i < descendants.getLength(); i++) {
                    Element element = (Element) descendants.item(i);
                    if (!Set.of("android.widget.TextView", "android.widget.Button").contains(element.getAttribute("class"))) continue;
                    if(id(element,"is3","geg"))continue;
                    String label = element.getAttribute("text").trim();
                    if (label.isBlank() || label.equalsIgnoreCase("Reply") || label.equals("回复")) continue;
                    if (label.matches("(?i)^(?:\\d+\\s*(?:s|m|h|d|w|y|秒|分钟|小时|天|周|月|年)(?:前|\\s+ago)?|\\d{1,4}[-/]\\d{1,2}(?:[-/]\\d{1,2})?|刚刚|Yesterday|昨天)$")) time = label;
                    else if (!label.matches("[0-9.,]+[KMB万亿]?")) labels.add(label);
                }
                if (labels.size() < 2 || labels.size() > 5 || time.isBlank()) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("nickname", labels.get(0)); row.put("text", labels.get(1)); row.put("time", time); row.put("replyTo", "");
                if (seen.add(commentKey(row))) rows.add(row);
                break;
            }
        }
        return rows;
    }

    private void captureCommentImage(Map<String,Object> row) throws Exception {
        if(!(row.get("media_bounds") instanceof int[] b))throw new IllegalStateException("评论图片缺少可见区域");
        var image=javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(device.screenshot()));
        if(image==null || b[0]<0 || b[1]<0 || b[2]>image.getWidth() || b[3]>image.getHeight() || b[2]<=b[0] || b[3]<=b[1])
            throw new IllegalStateException("评论图片不在可截图区域内");
        Path file=TikTokPaths.area(output,"images").resolve("comment_"+UUID.randomUUID()+".png");
        javax.imageio.ImageIO.write(image.getSubimage(b[0],b[1],b[2]-b[0],b[3]-b[1]),"png",file.toFile());
        row.put("comment_image_path",DouyinPathUtils.webPath(file.toString()));row.put("media_capture_mode","visible_frame");
    }

    private boolean isGridCover(Element node) {
        if (!node.getAttribute("class").equals("android.widget.ImageView")) return false;
        int[] b = bounds(node);
        int w = b[2] - b[0], h = b[3] - b[1];
        if (w < width / 5 || w > width / 2 || h < w || h > w * 2 || b[1] < height / 4) return false;
        for (org.w3c.dom.Node parent = node.getParentNode(); parent instanceof Element element; parent = parent.getParentNode()) {
            String type = element.getAttribute("class");
            if (type.contains("RecyclerView") || type.contains("GridView")) return true;
        }
        return false;
    }

    private static String commentKey(Map<String, Object> row) {
        return JSON.toJSONString(List.of(row.getOrDefault("nickname", ""), row.getOrDefault("text", ""),
                row.getOrDefault("time", ""), row.getOrDefault("replyTo", "")));
    }

    private static void writeCommentsResult(Path path, Map<String, Map<String, Object>> rows,boolean complete,String reason,long expected) throws Exception {
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.toJSONString(Map.of("comments", new ArrayList<>(rows.values()), "complete", complete,
                "collection_finished",true,"end_reason",reason,"totalComments",expected,"json_path",path.toString())));
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
    }

    String screenshot(Path file) throws Exception {
        Files.write(file, device.screenshot());
        return DouyinPathUtils.webPath(file.toString());
    }

    private String avatar(TikTokUi ui, byte[] screenshot, String stem) throws Exception {
        Optional<Element> candidate = ui.nodes().stream().filter(n -> "android.widget.ImageView".equals(n.getAttribute("class")))
                .filter(n -> {
                    int[] b = bounds(n); int w = b[2] - b[0], h = b[3] - b[1];
                    return w >= width / 12 && w <= width / 2 && Math.abs(w-h) <= w/5
                            && b[1] > height/25 && b[1] < height/3 && Math.abs((b[0]+b[2])/2-width/2) < width/4;
                }).max(Comparator.comparingInt(n -> bounds(n)[2]-bounds(n)[0]));
        if (candidate.isEmpty()) return "";
        java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(screenshot));
        if (image == null) return "";
        int[] b = bounds(candidate.get());
        if (b[0] < 0 || b[1] < 0 || b[2] > image.getWidth() || b[3] > image.getHeight()) return "";
        Path file = TikTokPaths.profile(output,"touxiang",UUID.randomUUID().toString());
        javax.imageio.ImageIO.write(image.getSubimage(b[0],b[1],b[2]-b[0],b[3]-b[1]), "png", file.toFile());
        return DouyinPathUtils.webPath(file.toString());
    }

    TikTokUi page() {
        checkCancelled();
        String source = device.source();
        if (Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_TRACE_UI", "false"))) {
            try {
                Path traces = TikTokPaths.area(output,"videosDir").resolve("trace");
                Files.createDirectories(traces);
                Files.writeString(traces.resolve(String.format("%05d.xml", ++traceSequence)), source);
            } catch (java.io.IOException e) { throw new IllegalStateException("TikTok 跟踪页面保存失败", e); }
        }
        TikTokUi ui = new TikTokUi(source);
        if (ui.requiresVerification()) {
            throw new IllegalStateException("TikTok 要求人工验证，请在模拟器中完成验证后继续采集");
        }
        if (ui.nodes().stream().map(TikTokUi::label).anyMatch(label -> label.contains("账号已退出登录")
                || label.contains("登录已过期") || label.toLowerCase(Locale.ROOT).contains("you have been logged out"))) {
            throw new IllegalStateException("TikTok 登录状态已失效，请在蓝叠中重新登录后继续采集");
        }
        if (ui.has("登录以继续使用搜索功能", "请登录后重试", "Log in to continue searching", "Log in to search")) {
            throw new IllegalStateException("TikTok 要求登录后才能搜索，请在蓝叠中手动完成登录");
        }
        if (ui.has("Too many attempts. Try again later.", "操作太频繁", "操作频繁，请稍后再试")) {
            throw new IllegalStateException("TikTok 限制当前操作，已中止本轮采集");
        }
        return ui;
    }
    TikTokUi await(Predicate<TikTokUi> ready, String description) throws Exception {
        return await(ready, description, 15000);
    }
    TikTokUi await(Predicate<TikTokUi> ready, String description, long milliseconds) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMillis(milliseconds).toNanos();
        do { TikTokUi ui = page(); if (ready.test(ui)) return ui; pause(500); } while (System.nanoTime() < deadline);
        throw new IllegalStateException("等待 TikTok " + description + "超时");
    }
    void click(Predicate<Element> predicate, String description) throws Exception { click(predicate, description, ""); }
    private void click(Predicate<Element> predicate, String description, String overrideId) throws Exception {
        TikTokUi ui = await(p -> p.nodes().stream().anyMatch(n -> !overrideId.isBlank() ? id(n, overrideId) : predicate.test(n)), description);
        Element node = ui.nodes().stream().filter(n -> !overrideId.isBlank() ? id(n, overrideId) : predicate.test(n)).findFirst().orElseThrow();
        tap(node); pause(400);
    }
    private boolean clickOptional(Predicate<Element> predicate) throws Exception {
        Optional<Element> found = page().nodes().stream().filter(predicate).findFirst();
        if (found.isEmpty()) return false;
        tap(found.get()); return true;
    }
    void tap(Element node) {
        int[] b = bounds(node);
        shell("input", "tap", Integer.toString((b[0] + b[2]) / 2), Integer.toString((b[1] + b[3]) / 2));
    }
    private static int[] bounds(Element node) {
        Matcher match = Pattern.compile("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]").matcher(node.getAttribute("bounds"));
        if (!match.matches()) return new int[]{0, 0, 0, 0};
        return new int[]{Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3)), Integer.parseInt(match.group(4))};
    }
    private static boolean id(Element node, String... ids) {
        for (String id : ids) if (!id.isBlank() && node.getAttribute("resource-id").endsWith(":id/" + id)) return true;
        return false;
    }
    private static boolean text(Element node, String... values) {
        for (String value : values) if (TikTokUi.label(node).equalsIgnoreCase(value)) return true;
        return false;
    }
    private void next() throws Exception {
        shell("input", "swipe", Integer.toString(width / 2), Integer.toString(height * 8 / 10),
                Integer.toString(width / 2), Integer.toString(height / 4), "650"); pause(700);
    }
    void back() throws Exception { shell("input", "keyevent", "4"); pause(400); }
    void shell(String... arguments) { checkCancelled(); device.shell(arguments); }
    private static void pause(long milliseconds) throws InterruptedException { Thread.sleep(milliseconds); }
    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("TikTok 采集已取消");
    }
    @Override public void close() { device.close(); }
}
