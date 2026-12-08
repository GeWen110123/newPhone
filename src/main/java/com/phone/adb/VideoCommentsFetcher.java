package com.phone.adb;

import com.phone.module.service.DouyinTaskService;
import com.phone.module.service.IAccountContentService;
import com.phone.module.service.IAccountService;
import com.phone.module.service.IAddressAccountContentService;
import io.appium.java_client.AppiumDriver;
import io.appium.java_client.MobileElement;
import io.appium.java_client.TouchAction;
import io.appium.java_client.android.AndroidDriver;
import io.appium.java_client.touch.WaitOptions;
import io.appium.java_client.touch.offset.PointOption;
import org.openqa.selenium.By;
import org.openqa.selenium.interactions.PointerInput;
import org.openqa.selenium.interactions.Sequence;
import com.alibaba.fastjson.JSON;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.time.Duration;
import java.util.*;

public class VideoCommentsFetcher {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(VideoCommentsFetcher.class.getName());

    /**
     * 是否点击评论者头像进入其主页补资料（昵称、头像、抖音号、粉丝/关注/获赞、签名、地区…）。
     *
     * <p>默认开启。`comment` 表的 nickname/touxiang/user_uid/fans_count/signature/region
     * 等列全部依赖这一步，关掉之后评论只剩正文，人员信息整列为空。</p>
     *
     * <p>代价是每跳一次主页约 3~6 秒，所以配套闸门：同一视频内同一昵称只跳一次
     * （同一个人常常在评论区出现多次）；不同评论者的人数上限
     * {@code DOUYIN_COMMENT_PROFILE_LIMIT} 默认 0 = 不限制（2026-12-08 起资料完整优先）。</p>
     */
    private static final boolean VISIT_COMMENTER_PROFILE =
            boolSetting("DOUYIN_COMMENT_PROFILE_ENABLED", true);

    /**
     * 单视频单轮最多进入多少个不同评论者的主页。
     *
     * <p>默认 0 = <b>不限制</b>（用户 2026-12-08 口径：资料完整优先，时间不重要）。
     * 原先默认 300，超过之后评论正文仍入库，但年龄/地区/粉丝等人员字段为空。</p>
     */
    private static final int PROFILE_LIMIT = intSetting("DOUYIN_COMMENT_PROFILE_LIMIT", 0);

    /**
     * 单视频评论采集上限（条）——<b>硬上限 2000</b>。
     *
     * <p>用户 2026-12-08 口径：评论超过 2000 条就只采 2000 条，上限钉死为 2000。
     * 配置项 {@code DOUYIN_COMMENT_LIMIT} 只能往下调（1~2000），填 0、负数或大于 2000
     * 都按 2000 处理，避免再出现"不限制/3000/5000"这类口径漂移。</p>
     */
    static final int COMMENT_HARD_LIMIT = 2000;
    private static final int COMMENT_LIMIT = commentLimit();

    /**
     * 同一视频单轮评论采集的时间预算（分钟）。
     *
     * <p>默认 0 = <b>不限制</b>（用户 2026-12-08 口径：一条视频采到底）。
     * 只有明确设成正数时才到点保存断点让出、下一轮从断点续采。原先默认 10 分钟，
     * 大号（3000+ 条评论）每轮只能采几十条，任务却已按条数置完成，断点再也没人续，
     * 表现就是"评论只有几十条却显示已完成"。</p>
     */
    private static final int COMMENT_SESSION_MINUTES =
            intSetting("DOUYIN_COMMENT_SESSION_MINUTES", 0);

    /** 连续滚不动多少屏算"停滞"（不是到底）。 */
    private static final int STALL_LIMIT = intSetting("DOUYIN_COMMENT_STALL_LIMIT", 8);

    /** 同一视频连续多少轮停滞后才放弃（避免无限重采）。 */
    private static final int STALL_ROUNDS_LIMIT = intSetting("DOUYIN_COMMENT_STALL_ROUNDS", 3);

    private static boolean boolSetting(String name, boolean fallback) {
        String value = setting(name);
        return value == null || value.isBlank() ? fallback : Boolean.parseBoolean(value.trim());
    }

    private static int intSetting(String name, int fallback) {
        String value = setting(name);
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 单视频评论条数上限：默认也是封顶 2000，只允许往下调。
     * 0 / 负数 / 超过 2000 一律按 2000 处理。
     */
    private static int commentLimit() {
        int configured = intSetting("DOUYIN_COMMENT_LIMIT", COMMENT_HARD_LIMIT);
        if (configured <= 0 || configured > COMMENT_HARD_LIMIT) return COMMENT_HARD_LIMIT;
        return configured;
    }

    private static String setting(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) value = System.getenv(name);
        return value;
    }

    // ✅ 新版40.9.0适配（实测2026-11-23评论区dump）：列表 RecyclerView id=rj9，
    //    主评论行 FrameLayout id=fpk（desc="昵称,内容,时间,·地区"），子回复行 FrameLayout id=k39
    //    （内部再嵌 ViewGroup id=fpk，两者缓存复用会互换）；
    //    统一按"rj9 直接子级 FrameLayout 且后代含 content"匹配，主/子行一并命中，
    //    子回复重复抓取由 existingComments 查重兜底。
    static final String COMMENT_ROWS =
            "//androidx.recyclerview.widget.RecyclerView[@resource-id='com.ss.android.ugc.aweme:id/rj9']"
            + "/android.widget.FrameLayout[.//*[@resource-id='com.ss.android.ugc.aweme:id/content']]"
            + " | //*[@resource-id='com.ss.android.ugc.aweme:id/flq']";
    // Fallback uses the semantic avatar/content structure, independent of obfuscated row IDs.
    static final String COMMENT_ROWS_FALLBACK = "//androidx.recyclerview.widget.RecyclerView//*[@resource-id='com.ss.android.ugc.aweme:id/content']/parent::*[.//*[@resource-id='com.ss.android.ugc.aweme:id/avatar' or contains(@content-desc,'头像')]]";
    // ✅ 新版适配：面板标题"评论 8111"的 id 由 e4l(含文本) 变为 e8h；e4l 现在是纯容器无文本，仍保留兼容
    static final String COMMENT_PANEL = "//*[@resource-id='com.ss.android.ugc.aweme:id/e8h' and contains(@text,'评论')]"
            + " | //*[@resource-id='com.ss.android.ugc.aweme:id/e4l' and contains(@text,'评论')]"
            + " | //*[contains(@text,'暂无评论') or contains(@text,'还没有评论')] | " + COMMENT_ROWS;
    // ✅ 新版适配：时间节点 id 由 e4t 变为 e8p（"10-24"/"5小时前"）
    static final String TIME_NODE = ".//*[@resource-id='com.ss.android.ugc.aweme:id/e8p' or @resource-id='com.ss.android.ugc.aweme:id/e4t']";

    /**
     * 评论区底部提示。
     *
     * <p>实测文案不止一种："没有更多了""暂时没有更多了""没有更多评论了""已显示全部评论"，
     * 因此改为包含匹配。旧写法额外加了 not(ancestor::*[@resource-id='...flq' or '...fpk' or '...k39'])，
     * 而这三个 id 正是评论列表容器——提示就在列表里，等于把自己要的节点整棵子树排除了，
     * 导致滚到底也识别不到（表现：界面明明显示"没有更多了"，程序却继续空滚直到判"未采完"）。</p>
     */
    static final String END_TIPS_XPATH = "//*["
            + "contains(@text,'没有更多') or contains(@text,'已显示全部') or contains(@text,'已加载全部')"
            + " or contains(@content-desc,'没有更多') or contains(@content-desc,'已显示全部')]"
            + "[not(@resource-id='com.ss.android.ugc.aweme:id/content')]"
            + "[not(ancestor::*[@resource-id='com.ss.android.ugc.aweme:id/descCon'])]";

    private List<MobileElement> commentRows() {
        // 用 UiReadGuard 读：无障碍偶发读不到（抖音主线程被渲染占住）时返回空列表，
        // 而不是把 30~40 秒的超时异常往上抛、被当成"评论采集中断"。
        List<MobileElement> rows = UiReadGuard.findElements(driver, By.xpath(COMMENT_ROWS), "读取评论行");
        return rows.isEmpty()
                ? UiReadGuard.findElements(driver, By.xpath(COMMENT_ROWS_FALLBACK), "读取评论行(兜底)")
                : rows;
    }

    private boolean onCommentPanel() {
        return !UiReadGuard.findElements(driver, By.xpath(COMMENT_PANEL), "判定评论区是否在前台").isEmpty()
                || !commentRows().isEmpty();
    }

    /**
     * 时长探测会按住进度条，抖音随之进入"精准调节进度"的清屏模式：右侧点赞/评论操作栏全部隐藏，
     * 只留返回、搜索和进度条。此时点一下画面即可恢复操作栏（实测不会暂停视频）。
     */
    private void ensureActionBarVisible() {
        try {
            if (!driver.findElements(By.xpath("//*[starts-with(@content-desc,'评论')]")).isEmpty()) return;
            if (driver.findElements(By.xpath("//*[@content-desc='进度条']")).isEmpty()) return;
            int width = driver.manage().window().getSize().width;
            int height = driver.manage().window().getSize().height;
            new TouchAction<>(driver).tap(PointOption.point(width / 2, (int) (height * 0.45))).perform();
            Thread.sleep(1200);
            boolean restored = !driver.findElements(By.xpath("//*[starts-with(@content-desc,'评论')]")).isEmpty();
            if (restored) System.out.println("清屏模式已退出，评论操作栏已恢复");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.fine("恢复评论操作栏失败: " + e.getMessage());
        }
    }

    /**
     * 若当前已回到视频详情页（评论入口按钮可见），直接重新点开评论面板。
     * 720x1600 下评论者资料页可能多跳一层，back 一次回到的是详情页而非面板。
     */
    private boolean reopenCommentPanel() {
        try {
            String[] commentsBtnXpaths = {
                    "//*[starts-with(@content-desc,'评论') and not(contains(@content-desc,'放大'))]",
                    "//*[@resource-id='com.ss.android.ugc.aweme:id/d+_']",
                    "//*[contains(@resource-id,'comment') and @clickable='true']"};
            for (String xpath : commentsBtnXpaths) {
                List<MobileElement> btns = driver.findElements(By.xpath(xpath));
                if (!btns.isEmpty()) {
                    btns.get(0).click();
                    Thread.sleep(2000);
                    if (onCommentPanel()) {
                        System.out.println("已重新打开评论区面板（多跳返回恢复）");
                        return true;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignore) {
        }
        return false;
    }

    /**
     * 当前是否停在视频详情页：评论面板没打开，但"评论"入口/进度条还在。
     *
     * <p>必须和"评论区面板"分开判：停在详情页时按 back 会直接把这条视频退掉，
     * 只能重新点评论入口；停在别人主页/搜索页时才该用 back。两者混着判就会多退一层，
     * 退到主页作品流里，后面连"下一条视频"都滑不动。</p>
     */
    private boolean onVideoDetailPage() {
        return !UiReadGuard.findElements(driver, By.xpath(
                "//*[@content-desc='进度条' or starts-with(@content-desc,'评论')]"), "判定视频详情页").isEmpty();
    }

    /**
     * 把评论区面板找回来；返回 false 表示已经无法用"返回 / 重新点入口"纠正。
     *
     * <p>两条真实的现场（2026-12-08 抓到的 comment_stall 源码）：
     * 点评论者头像跳主页后没回到面板、面板被误触关掉。前者要 back，后者要重新点评论入口。</p>
     */
    private boolean restoreCommentPanel() {
        for (int attempt = 0; attempt < 3; attempt++) {
            SystemDialogGuard.dismiss(driver);
            if (onCommentPanel()) return true;
            if (onVideoDetailPage()) {
                if (reopenCommentPanel()) return true;
            } else {
                UiReadGuard.runQuietly(() -> driver.navigate().back(), "恢复评论区：返回上一层");
            }
            try {
                Thread.sleep(attempt == 0 ? 1200 : 2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return onCommentPanel();
            }
            if (onCommentPanel()) return true;
        }
        return onCommentPanel();
    }

    /** 现场页面类型（只用于诊断日志）：面板丢失时最需要知道"现在到底停在哪一页"。 */
    private String describePage() {
        try {
            String src = driver.getPageSource();
            if (src == null) return "未知";
            if (src.contains(":id/flq") || src.contains(":id/rj9")) return "评论区";
            if ((src.contains("抖音号：") || src.contains("抖音号:")) && src.contains("粉丝")) return "用户主页";
            if (src.contains("综合") && src.contains("用户")) return "搜索结果页";
            if (src.contains("进度条")) return "视频详情页";
            return "其他页面";
        } catch (Exception e) {
            return "读取失败";
        }
    }

    /** 留存页面源码便于离线诊断（统一前缀 + 时间戳）。 */
    private void saveCommentDiag(String prefix, String tag) {
        try {
            String src = driver.getPageSource();
            java.nio.file.Path diag = java.nio.file.Paths.get(DouyinPathUtils.resolve("videosDir"),
                    prefix + "_" + tag.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + System.currentTimeMillis() + ".xml");
            java.nio.file.Files.writeString(diag, src == null ? "" : src);
            System.err.println("页面诊断源码已留存: " + diag);
        } catch (Exception ignore) {
        }
    }

    private void ensureActive() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("采集已取消");
    }

    private java.util.function.LongSupplier nanoClock = System::nanoTime;
    /** 单视频评论预算（分钟），0 = 不限制。实例字段便于单测覆盖。 */
    private int commentSessionMinutes = COMMENT_SESSION_MINUTES;
    private static class YieldComments extends RuntimeException { }

    /**
     * 滚动途中评论区面板丢了（页面被带到评论者主页/搜索页），且恢复不回来。
     *
     * <p>以前这种情况不抛异常，表现是"连续 8 屏 0 新增"→ 被判成"滚动停滞"，
     * 于是把一条 5895 条评论的视频只留了 264 条就换下一个，日志还写着"列表推不动"，
     * 完全误导排查方向（2026-12-08 现场：停在评论者主页 10 屏）。</p>
     */
    static class CommentPanelLostException extends RuntimeException {
        CommentPanelLostException(String message) { super(message); }
    }

    private void yieldIfWaiting(String device, long started) {
        // 单条视频每轮最多采这么久，到点保存断点让出，下一轮从断点位置继续。
        //
        // 原先是"3 分钟 + 队列里有待执行任务"才让出。但 status=0 的任务长期存在，
        // 等于每条视频都只采 3 分钟就被切断，攒不下多少评论；现在只按时间预算算，
        // 且切分点是"这条视频采到哪儿"而不是"整轮结束"。
        //
        // 默认预算 0 = 不限制：一路采到"没有更多"、停滞上限或单视频 2000 条硬上限为止。
        if (commentSessionMinutes > 0
                && nanoClock.getAsLong() - started >= java.util.concurrent.TimeUnit.MINUTES.toNanos(commentSessionMinutes)) {
            throw new YieldComments();
        }
    }

    static String commentKey(String nickname, String text, String time, String replyTo) {
        return JSON.toJSONString(Arrays.asList(nickname, text, time, replyTo));
    }

    private AppiumDriver<MobileElement> driver;
    /** 连续"滚不动"的轮数，随断点持久化，用于放弃判断。 */
    private int stallRounds = 0;
    /**
     * 本视频已尝试过主页跳转的评论者昵称。
     *
     * <p>同一个人经常在评论区出现多次（被回复的人尤其明显），逐条跳主页会把时间预算吃干；
     * 按昵称去重后，跳转次数从"评论条数"降到"不同评论者个数"。
     * 失败的也记在这里，避免同一个人在下一屏反复重试。</p>
     */
    private final Set<String> profiledNames = new HashSet<>();
    /**
     * 昵称 → 已抓到的资料。
     *
     * <p>同一个人常在评论区出现多次，只跳一次主页是对的；但第二次出现时若直接返回空，
     * 那条评论的人员字段就白丢了。这里缓存第一次的结果供后续复用，
     * 断点续采时也会用已入库评论重建缓存。</p>
     */
    private final Map<String, Map<String, Object>> profileCache = new HashMap<>();
    /** 本轮新跳了几个人主页。上限按"单轮"算而不是按视频累计，否则大视频永远补不满。 */
    private int profileVisitedThisRound = 0;
    /** 上限提示只打一次，避免每条评论都刷一遍。 */
    private boolean profileLimitLogged = false;
    private final IAccountContentService accountContentService;
    private final IAddressAccountContentService addressAccountContentService;
    private final IAccountService accountService;
    public VideoCommentsFetcher(AppiumDriver<MobileElement> driver,DouyinTaskService douyinTaskService,
                                IAccountContentService accountContentService,
                                IAddressAccountContentService addressAccountContentService,
                                IAccountService accountService) {
        this.douyinTaskService = douyinTaskService;
        this.driver = driver;
        this.accountContentService = accountContentService;
        this.addressAccountContentService = addressAccountContentService;
        this.accountService = accountService;
    }
    @Autowired
    private DouyinTaskService douyinTaskService;


    /**
     * 从一条已采集的评论反推评论者资料，用于断点续采时重建缓存。
     *
     * <p>没有 `user_uid` 的评论说明当时没跳主页，返回 null 表示"无可复用资料"。</p>
     */
    private static Map<String, Object> profileFromComment(Map<String, Object> comment) {
        String userId = Objects.toString(comment.get("user_uid"), "").trim();
        if (userId.isEmpty()) return null;
        Map<String, Object> info = new HashMap<>();
        info.put("id", userId);
        info.put("nickname", comment.get("nickname"));
        info.put("touxiang", comment.get("touxiang"));
        info.put("fans_count", comment.get("fans_count"));
        info.put("follow_count", comment.get("follow_count"));
        info.put("likes_count", comment.get("likes_count"));
        info.put("works_count", comment.get("works_count"));
        info.put("region", comment.get("region"));
        info.put("zhuye", comment.get("zhuye"));
        info.put("signature", comment.get("signature"));
        info.put("gender", comment.get("gender"));
        info.put("age", comment.get("age"));
        info.put("profile_text", comment.get("profile_text"));
        info.put("ip_location", comment.get("ip_location"));
        info.put("real_name", comment.get("real_name"));
        return info;
    }

    /**
     * 抓取某条评论的作者主页资料，内含三道闸门：开关、单视频人数上限、同一昵称只跳一次。
     *
     * <p>返回空 Map 表示"本轮不抓"或"抓失败"，调用方回落到评论区昵称，不影响评论入库。</p>
     */
    private Map<String, Object> profileCommenter(String type, String accountName, String vUid,
            MobileElement row, String nickname, String deviceId) {
        if (!VISIT_COMMENTER_PROFILE) return Map.of();
        String name = nickname == null ? "" : nickname.trim();
        // 昵称读不到就无从校验进的是谁的主页，宁可留空也不要错抓一个人回来。
        if (name.isEmpty()) return Map.of();
        // 这个人本轮已经跳过了：直接复用自己的缓存，别再空手而归。
        Map<String, Object> cached = profileCache.get(name);
        if (cached != null) return cached;
        if (profiledNames.contains(name)) return Map.of();
        if (profileVisitedThisRound >= effectiveProfileLimit()) {
            if (!profileLimitLogged) {
                profileLimitLogged = true;
                LOG.info("本轮评论者资料已达上限 " + PROFILE_LIMIT + " 人，后续评论只采正文，"
                        + "人员信息留到下一轮续采 video=" + vUid);
            }
            return Map.of();
        }
        profiledNames.add(name);
        profileVisitedThisRound++;

        DouyinCrawler crawler = new DouyinCrawler((AndroidDriver<MobileElement>) driver,
                accountContentService, addressAccountContentService,
                accountService, douyinTaskService);
        Map<String, Object> info = fetchUserFromAvatar(type, accountName, vUid, row,
                (AndroidDriver<MobileElement>) driver, crawler, deviceId);
        if (info.get("id") != null && !Objects.toString(info.get("id"), "").isEmpty()) {
            profileCache.put(name, info);
        }
        if (profileVisitedThisRound % 20 == 0) {
            LOG.info("本轮评论者资料进度 " + profileVisitedThisRound
                    + (PROFILE_LIMIT > 0 ? "/" + PROFILE_LIMIT : "（不限上限）")
                    + " 人（视频累计 " + profiledNames.size() + " 人）video=" + vUid);
        }
        return info;
    }

    /** 0 = 不限制，返回 MAX_VALUE 让“已达上限”的判断永不成立。 */
    private static int effectiveProfileLimit() {
        return PROFILE_LIMIT > 0 ? PROFILE_LIMIT : Integer.MAX_VALUE;
    }

    private Map<String, Object> fetchUserFromAvatar(String type, String accountName, String vUid,
            MobileElement commentNode, AndroidDriver driver, DouyinCrawler crawler, String deviceId) {
        Map<String, Object> userInfo = new HashMap<>();
        boolean entered = false;
        try {
            ensureActive();
            // Read the nickname before navigating: the comment element is stale on a profile page.
            String commenterName = commentNode.findElement(By.xpath(
                    ".//*[@resource-id='com.ss.android.ugc.aweme:id/title']")).getText().trim();
            MobileElement avatar = commentNode.findElement(By.xpath(
                    ".//*[@resource-id='com.ss.android.ugc.aweme:id/avatar' or contains(@content-desc,'头像')]"));
            if (!avatar.isDisplayed()) return userInfo;
            avatar.click();
            entered = true;
            Thread.sleep(1500);
            if (onCommentPanel()) {
                entered = false;
                return userInfo;
            }
            userInfo = crawler.fetchAccountInfo("2", "2", deviceId, commenterName);
            String userId = Objects.toString(userInfo.get("id"), "");
            if (!userId.isEmpty()) {
                if ("1".equals(type)) {
                    douyinTaskService.storeAccountByAccount(vUid, deviceId, userId, accountName, userInfo);
                } else {
                    douyinTaskService.storeAccountByAddressAccount(vUid, deviceId, userId, accountName, userInfo);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("评论者采集被中断", e);
        } catch (Exception e) {
            if (e instanceof DouyinTaskService.ProfileStorageException) throw (DouyinTaskService.ProfileStorageException) e;
            LOG.log(java.util.logging.Level.WARNING, "评论者资料获取失败 video=" + vUid, e);
        } finally {
            if (entered) {
                // A DB/profile exception must not leave subsequent scrolls on the user's profile.
                // ✅ 返回评论区可能因页面加载慢/资料页多跳一层而一次 back 不够，带重试恢复
                UiReadGuard.runQuietly(() -> driver.navigate().back(), "从评论者主页返回评论区");
                boolean restored = false;
                for (int retry = 0; retry < 4 && !restored; retry++) {
                    try { Thread.sleep(retry == 0 ? 1200 : 2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                    // 系统权限弹窗会整页盖住评论面板，先点掉再判断，否则会误判成"评论区丢失"并中止整轮。
                    SystemDialogGuard.dismiss(driver);
                    if (onCommentPanel()) {
                        restored = true;
                    } else if (reopenCommentPanel()) {
                        // ✅ 720x1600 多跳资料页场景：back 已回到视频详情页（评论面板被关闭），
                        //    此时继续 back 会退出视频，应直接重新点评论入口打开面板。
                        restored = true;
                    } else {
                        // 仍停在作者主页或资料子页，再返回一层
                        UiReadGuard.runQuietly(() -> driver.navigate().back(), "再返回一层");
                    }
                }
                if (!restored) {
                    if (UiReadGuard.consecutiveUnreadable() > 0) {
                        // 界面根本读不到时，判断不了现在停在哪一页。这种情况不能按"评论区丢失"
                        // 中止整轮（2026-12-07 实测：37 秒无障碍超时后被判成评论区丢失，整个视频的
                        // 评论白采）；留给下一条视频的 ensureVideoDetailPage 去纠正，评论走断点续采。
                        LOG.warning("界面读不到，跳过评论区恢复检查 video=" + vUid);
                    } else if (!onCommentPanel()) {
                        saveCommentDiag("no_comment_restore", vUid);
                        throw new IllegalStateException("未能恢复评论区，停止本轮避免误采");
                    }
                }
            }
        }
        return userInfo;
    }

    public static int parseDouyinCount(String text) {
        if (text == null) return -1;
        if (text.contains("暂无评论") || text.contains("还没有评论")) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(万|亿|[wWkK])?")
                .matcher(text.replace(",", "").replace("，", ""));
        if (!m.find()) return -1;
        double value = Double.parseDouble(m.group(1));
        String unit = m.group(2);
        if ("万".equals(unit) || "w".equalsIgnoreCase(unit)) value *= 10000;
        else if ("亿".equals(unit)) value *= 100000000;
        else if ("k".equalsIgnoreCase(unit)) value *= 1000;
        return (int) Math.min(Integer.MAX_VALUE, value);
    }

    private String saveCheckpoint(String videosDir, String uid, String deviceId, int total,
            List<Map<String, Object>> comments, boolean complete, int stallRounds) throws IOException {
        java.nio.file.Path dir = java.nio.file.Paths.get(videosDir);
        java.nio.file.Files.createDirectories(dir);
        String name = (deviceId + "_" + uid).replaceAll("[^a-zA-Z0-9_-]", "_");
        java.nio.file.Path path = dir.resolve("comments_" + name + ".json");
        java.nio.file.Path temp = java.nio.file.Files.createTempFile(dir, "comments_", ".tmp");
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("totalComments", total);
        output.put("comments", comments);
        output.put("complete", complete);
        // 记录连续"滚不动"的轮数：断点续采时接着累加，避免同一视频被无限重跑。
        output.put("stall_rounds", stallRounds);
        // 已抓过资料的评论者昵称：下一轮续采跳过他们，不再重复跳主页。
        output.put("profiled", new ArrayList<>(profiledNames));
        output.put("json_path", path.toString());
        try {
            java.nio.file.Files.writeString(temp, JSON.toJSONString(output), java.nio.charset.StandardCharsets.UTF_8);
            try {
                java.nio.file.Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                java.nio.file.Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temp);
        }
        return path.toString();
    }

    /**
     * 断点续采时快速滚回上次停下的位置。
     *
     * <p>以"最后一条已采评论的正文"为锚点，滚到它重新出现在屏幕上为止。
     * 找不到锚点（例如锚点是展开后才出现的子回复）时按屏数估算兜底。</p>
     */
    private void fastForwardToResume(List<Map<String, Object>> collected) {
        if (collected.size() < 8) return;   // 太少，直接从顶部开始更稳
        // 锚点优先取"主评论"（replyTo 为空）：子回复是展开后才出现在列表里的，
        // 拿它当锚点在未展开状态下永远找不到，会一路滚过头把中间未采的评论漏掉。
        String anchor = "";
        for (int i = collected.size() - 1; i >= 0 && anchor.isBlank(); i--) {
            Map<String, Object> item = collected.get(i);
            Object replyTo = item.get("replyTo");
            if (replyTo != null && !replyTo.toString().isBlank()) continue;
            Object text = item.get("text");
            anchor = text == null ? "" : text.toString().trim();
        }
        if (anchor.isBlank()) {
            Object text = collected.get(collected.size() - 1).get("text");
            anchor = text == null ? "" : text.toString().trim();
        }
        if (anchor.length() > 12) anchor = anchor.substring(0, 12);

        // 滑动幅度 0.25 屏时每屏大约 2 条评论，按"已采条数 / 2"估算要滚的屏数，只多滚 2 屏做保险。
        // 既有上界（不会滚过头太多），也不会像全量重扫那样把整轮预算耗在原地。
        int maxSwipes = (int) Math.min(600, Math.max(6, Math.ceil(collected.size() / 2.0) + 2));
        int done = 0;
        try {
            for (; done < maxSwipes; done++) {
                // 每 3 屏校验一次锚点（每次 pageSource 约 1 秒，太频繁会吃掉采集预算）
                if (done % 3 == 0 && !anchor.isBlank() && driver.getPageSource().contains(anchor)) break;
                swipeCommentPanel();
                Thread.sleep(450);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.fine("断点快速回滚中断: " + e.getMessage());
        }
        LOG.info("评论断点续采：已快速滚过 " + done + "/" + maxSwipes + " 屏回到上次位置"
                + "（已采 " + collected.size() + " 条）");
    }

    /**
     * 从候选节点里挑出真正的"底部提示"文案。
     *
     * <p>提示本身很短（"没有更多了""已显示全部评论"），而评论正文里也可能出现"没有更多"之类的字眼。
     * 这里按文本长度和是否可见做一层过滤，避免把长评论误判成列表到底。</p>
     */
    private String matchedEndTip(List<MobileElement> candidates) {
        for (MobileElement node : candidates) {
            try {
                if (!node.isDisplayed()) continue;
                String text = node.getText();
                if (text == null || text.isBlank()) text = node.getAttribute("content-desc");
                if (text == null) continue;
                text = text.trim();
                if (text.isEmpty() || text.length() > 20) continue;
                if (text.contains("没有更多") || text.contains("已显示全部") || text.contains("已加载全部")) {
                    return text;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 评论区折叠时会出现"查看更多/展开更多"，纯滑动加载不出来，需要点一次。 */
    private boolean tryTapLoadMore() {
        String[] xpaths = {
                "//*[contains(@text,'查看更多')]",
                "//*[contains(@text,'展开更多')]",
                "//*[contains(@text,'点击加载')]",
                "//*[contains(@text,'加载更多')]"
        };
        for (String xpath : xpaths) {
            try {
                List<MobileElement> nodes = driver.findElements(By.xpath(xpath));
                for (MobileElement node : nodes) {
                    if (!node.isDisplayed()) continue;
                    node.click();
                    Thread.sleep(1500);
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    /**
     * 单次滑动的纵向幅度（占屏高比例）。原先 0.50 屏一滑，评论列表会被整片带过，
     * 中间条目来不及进入可读区域，实测容易漏采；改为 0.25 屏（约原来的一半），
     * 每屏稳定读到 2~3 条，宁多滑几次也不跳条。
     *
     * <p><b>起点固定 0.88 屏（720x1600 下 1408px），不要再下探到 0.97。</b>
     * 2026-12-08 20:00 实测：详情页/评论面板底部的"发条评论，和大家一起讨论"输入栏
     * 占据 y≈1500~1575，0.97 屏 = 1552 正好按在这条输入栏上，触摸被输入框消费，
     * 评论列表一格都不动——日志表现就是 page 一路递增、collected 永远停在首屏那几条。
     * 同页对照：起点 1552 滑完画面完全没变；起点 1408（0.88 屏）滑完正常滚动。</p>
     *
     * <p><b>注意：{@link #SWIPE_FLOOR_RATIO} 与这里是耦合的。</b>
     * 终点取 {@code max(FLOOR*h, startY - DISTANCE*h)}，当前 0.88-0.25 恰好等于 0.63，
     * 两者正好卡在边界上。以后若要加大幅度，必须同步下调 FLOOR，否则幅度会被 FLOOR 钳死、
     * 改 DISTANCE 完全无效。</p>
     */
    private static final double SWIPE_DISTANCE_RATIO = 0.25;
    /** 终点不得高于 0.63 屏：再往上就拖进上半屏视频区，评论面板会被收起。 */
    private static final double SWIPE_FLOOR_RATIO = 0.63;

    /** 在评论面板内部做一次"慢拖"，比瞬时 moveTo 更可靠（后者常被当成 fling，滚 1 行就停）。 */
    private void swipeCommentPanel() {
        int w = driver.manage().window().getSize().width;
        int h = driver.manage().window().getSize().height;
        int x = w / 2;
        int startY = (int) (h * 0.88);
        int endY = Math.max((int) (h * SWIPE_FLOOR_RATIO), (int) (startY - h * SWIPE_DISTANCE_RATIO));
        try {
            PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "comment-scroll");
            Sequence swipe = new Sequence(finger, 1);
            swipe.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(), x, startY));
            swipe.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
            // 慢拖 450ms，避免被系统判成 fling（一甩滚过头，中间评论来不及进入可读区）。
            swipe.addAction(finger.createPointerMove(Duration.ofMillis(450),
                    PointerInput.Origin.viewport(), x, endY));
            swipe.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
            driver.perform(Collections.singletonList(swipe));
        } catch (Exception e) {
            LOG.fine("评论面板滑动失败，退回 TouchAction: " + e.getMessage());
            try {
                new TouchAction<>(driver)
                        .press(PointOption.point(x, startY))
                        .waitAction(WaitOptions.waitOptions(Duration.ofMillis(300)))
                        .moveTo(PointOption.point(x, endY))
                        .release()
                        .perform();
            } catch (Exception ignored) {
            }
        }
    }

    public Map<String, Object> fetchAllComments(String type,String accountName,String uid ,String devId ,int videoCount, String videosDir, String count) {
        List<Map<String, Object>> commentsList = new ArrayList<>();
        Set<String> existingComments = new HashSet<>();
        stallRounds = 0;
        profiledNames.clear();
        profileCache.clear();
        profileVisitedThisRound = 0;
        profileLimitLogged = false;
        int totalComments = -1;
        boolean opened = false;
        boolean complete = false;
        boolean deferred = false;
        boolean checkpointLoaded = false;
        long started = nanoClock.getAsLong();
        String commentsFile = null;

        try {
            java.nio.file.Path previous = java.nio.file.Paths.get(videosDir, "comments_"
                    + (devId + "_" + uid).replaceAll("[^a-zA-Z0-9_-]", "_") + ".json");
            if (java.nio.file.Files.exists(previous)) {
                Map<String, Object> checkpoint = JSON.parseObject(java.nio.file.Files.readString(previous));
                if (checkpoint == null || !(checkpoint.get("comments") instanceof List<?> saved)) {
                    throw new IOException("已有评论断点格式无效: " + previous);
                }
                for (Object item : saved) {
                    if (!(item instanceof Map<?, ?>)) throw new IOException("已有评论断点存在无效评论: " + previous);
                    Map<String, Object> comment = (Map<String, Object>) item;
                    String key = commentKey(Objects.toString(comment.get("source_nickname"), Objects.toString(comment.get("nickname"), "")),
                            Objects.toString(comment.get("text"), ""), Objects.toString(comment.get("time"), ""),
                            Objects.toString(comment.get("replyTo"), ""));
                    if (existingComments.add(key)) commentsList.add(comment);
                }
                commentsFile = previous.toString();
                Object savedStalls = checkpoint.get("stall_rounds");
                if (savedStalls instanceof Number number) stallRounds = number.intValue();
                // 上一轮已经跳过的评论者，本轮不再跳；少了这段，每轮续采都会从头把同一批人再跳一遍。
                if (checkpoint.get("profiled") instanceof List<?> savedProfiles) {
                    for (Object profile : savedProfiles) {
                        String profileName = Objects.toString(profile, "").trim();
                        if (!profileName.isEmpty()) profiledNames.add(profileName);
                    }
                }
                // 用断点里已带资料的评论重建缓存：续采时同一人再次出现，直接复用而不是留空。
                for (Map<String, Object> savedComment : commentsList) {
                    Map<String, Object> cachedProfile = profileFromComment(savedComment);
                    if (cachedProfile != null) {
                        profileCache.putIfAbsent(
                                Objects.toString(savedComment.get("source_nickname"), "").trim(), cachedProfile);
                    }
                }

                // 上一轮已经滚到评论区底部并标记完成：直接复用断点，不再重开面板空滚一遍。
                // 缺了这段时，即使断点里 complete=true，每轮也会重新打开评论区从头滚到"没有更多了"，
                // 表现为"评论明明抓完了却迟迟不结束"。
                if (Boolean.TRUE.equals(checkpoint.get("complete")) && !commentsList.isEmpty()) {
                    Map<String, Object> reused = new HashMap<>();
                    Object total = checkpoint.get("totalComments");
                    reused.put("totalComments", total instanceof Number n ? n.intValue() : total);
                    reused.put("comments", commentsList);
                    reused.put("json_path", commentsFile);
                    reused.put("complete", true);
                    reused.put("deferred", false);
                    LOG.info("评论断点已完整，直接复用不重复采集 video=" + uid
                            + " collected=" + commentsList.size() + " expected=" + total);
                    return reused;
                }
            }
            checkpointLoaded = true;
            // 续采起点条数：用来判断"这一轮到底有没有真的往前推进"。
            // 面板丢失只算可恢复的页面故障，不该像"滚动停滞"那样吃满 3 轮就把 264 条当成采完了；
            // 但如果一轮下来一条新增都没有、还丢了面板，那就是真的推不动，才计一轮停滞兜底。
            int resumedCount = commentsList.size();
            //          打开评论区
            // ✅ 调用方（addressVideosAndComments）可能在页面尚在视频详情页时已预点击评论入口，
            //    先检测面板是否已打开，避免重复查找入口
            opened = onCommentPanel();
            if (opened) {
                System.out.println("评论区面板已打开（调用方预点击）");
            }
            // ✅ 新增兜底 XPath：content-desc 含"评论"的入口（排除"放大评论区"）
            String[] commentsBtnXpaths = {
                    "//*[starts-with(@content-desc,'评论') and not(contains(@content-desc,'放大'))]",
                    "//*[@resource-id='com.ss.android.ugc.aweme:id/d+_']",
                    "//*[contains(@resource-id,'comment') and @clickable='true']"};
            // ✅ 录屏后页面可能漂移（视频播完自动切换/采集流程停在作者主页），按钮查找加等待重试；
            //    重试时若检测到作者主页（抖音号/粉丝/获赞）则 back 返回视频详情页；
            //    多次找不到时留存页面源码便于离线诊断
            for (int attempt = 0; attempt < 4 && !opened; attempt++) {
                AnrGuard.recover(driver);
                ensureActionBarVisible();
                if (attempt > 0) {
                    // 720x1600：录屏结束视频播完会自动跳进"合集页"（收藏合集/更新至第X集），
                    // 该页没有评论入口，点页面"返回"按钮回到视频详情页再找。
                    boolean onCollectionPage = !driver.findElements(By.xpath(
                            "//*[contains(@text,'收藏合集') or contains(@text,'更新至第')]")).isEmpty();
                    if (onCollectionPage) {
                        System.out.println("检测到合集页（录屏后自动跳转），返回视频详情页再找评论入口");
                        List<MobileElement> backBtns = driver.findElements(By.xpath("//*[@content-desc='返回']"));
                        if (!backBtns.isEmpty()) {
                            backBtns.get(0).click();
                        } else {
                            driver.navigate().back();
                        }
                        Thread.sleep(2000);
                    }
                    // 地点/POI 详情页特征："N人打卡"。录屏结束时若点到定位标签就会跳到这里，
                    // 本页的"254条评论"是地点评论，不是视频评论区，先返回详情页。
                    boolean onPoiPage = !driver.findElements(By.xpath(
                            "//*[contains(@text,'人打卡')]")).isEmpty();
                    if (onPoiPage) {
                        System.out.println("检测到地点详情页（录屏后误跳转），返回视频详情页再找评论入口");
                        driver.navigate().back();
                        Thread.sleep(2000);
                    }
                    // 作者主页特征：同时存在"抖音号：xxx"和"粉丝/获赞"；在此页面点击只会进作品，先返回上一页
                    boolean hasDouyinId = !driver.findElements(By.xpath(
                            "//*[contains(@text,'抖音号：') or contains(@text,'抖音号:')]")).isEmpty();
                    boolean hasFans = !driver.findElements(By.xpath(
                            "//*[@text='粉丝' or @text='获赞']")).isEmpty();
                    if (hasDouyinId && hasFans) {
                        System.out.println("检测到停留在作者主页，返回视频详情页再找评论入口");
                        driver.navigate().back();
                        Thread.sleep(2000);
                    } else {
                        Thread.sleep(2500);
                    }
                }
                for (String xpath : commentsBtnXpaths) {
                    List<MobileElement> btns = driver.findElements(By.xpath(xpath));
                    if (!btns.isEmpty()) {
                        btns.get(0).click();
                        Thread.sleep(2000);
                        opened = onCommentPanel();
                        if (!opened) continue;
                        System.out.println("成功打开视频 " + (videoCount + 1) + " 的评论区");
                        break;
                    }
                }
            }
            if (!opened) {
                System.err.println("无法打开视频 " + (videoCount + 1) + " 的评论区");
                try {
                    String src = driver.getPageSource();
                    java.nio.file.Path diag = java.nio.file.Paths.get(videosDir, "no_comment_entry_"
                            + (devId + "_" + uid).replaceAll("[^a-zA-Z0-9_-]", "_") + ".xml");
                    java.nio.file.Files.writeString(diag, src);
                    System.err.println("评论入口未识别，页面源码已留存: " + diag);
                } catch (Exception ignore) {
                }
                throw new IllegalStateException("评论入口或面板未识别，不能当作零评论");
            }
            try {
                totalComments = parseDouyinCount(count);
                if (totalComments < 0) throw new IllegalArgumentException("未知评论数量");
                System.out.println("视频总评论数: " + totalComments);
            } catch (Exception e) {
                    try {
                        // ✅ 新版适配：评论总数节点 e8h（文本如"评论 8111"），旧版 e4l 保留兼容
                        MobileElement totalCommentsEl = driver.findElement(By.xpath(
                                "//*[@resource-id='com.ss.android.ugc.aweme:id/e8h' and contains(@text,'评论')]"
                                + " | //*[@resource-id='com.ss.android.ugc.aweme:id/e4l' and contains(@text,'评论')]"
                        ));
                    String totalText = totalCommentsEl.getText().trim();

                    totalComments = parseDouyinCount(totalText);
                } catch (Exception e1) {
                    if (!driver.findElements(By.xpath("//*[contains(@text,'暂无评论') or contains(@text,'还没有评论')]")).isEmpty()) {
                        totalComments = 0;
                    } else {
                        LOG.warning("评论数量未知，将按页面实际内容采集 video=" + uid);
                    }
                }
            }

            // 3. 滑动加载评论循环
            // 上限只做物理兜底（20000 屏 ≈ 8 小时）；真正的结束条件是"没有更多"、停滞判定，
            // 或单视频评论条数触到硬上限（默认封顶 2000，见 COMMENT_HARD_LIMIT）。
            int maxScrolls = 20000;
            int commentLimit = COMMENT_LIMIT;
            int scrollCount = 0;
            // 断点续采：先把列表快速滚回上次停下的位置。否则每轮都从头重读已采评论，
            // 三分钟配额全耗在原地——这正是"每轮只多十几条、永远采不完"的直接原因。
            fastForwardToResume(commentsList);

//           开始获取评论
            int noNewCount = 0; // 连续滑动页面未变化计数
            boolean loadMoreTried = false;
            String previousViewport = "";
            while (scrollCount < maxScrolls && commentsList.size() < commentLimit) {
                ensureActive();
                yieldIfWaiting(devId, started);
                AnrGuard.recover(driver);
                // 系统权限弹窗会盖住整个评论区（实测"允许访问照片和媒体文件"），点掉后再继续抓。
                SystemDialogGuard.dismiss(driver);
                boolean hasNewThisScroll = false;
                Set<String> seenRepliesThisScroll = new HashSet<>();

                // --------------------------
                // 1. 抓取主评论（FrameLayout/flq）
                // --------------------------
                // ✅ 新版适配：主评论容器由 e1-xxx 改为 flq（RecyclerView rkp 的直接子级）
                List<MobileElement> commentElements = commentRows();
                StringBuilder viewport = new StringBuilder();
                for (MobileElement row : commentElements) {
                    for (MobileElement content : row.findElements(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/title' or @resource-id='com.ss.android.ugc.aweme:id/content']"))) {
                        viewport.append(content.getText()).append('|');
                    }
                }
                boolean viewportChanged = !previousViewport.equals(viewport.toString());
                previousViewport = viewport.toString();

                for (int rowIndex = 0; rowIndex < commentElements.size() && commentsList.size() < commentLimit; rowIndex++) {
                    ensureActive();
                    yieldIfWaiting(devId, started);
                    List<MobileElement> currentRows = commentRows();
                    if (rowIndex >= currentRows.size()) break;
                    MobileElement el = currentRows.get(rowIndex);
                    String nickname = "", text = "", time = "", replyTo = "";

                    try {
                        nickname = el.findElement(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/title']")).getText().trim();
                    } catch (Exception ignored) {
                    }
                    try {
                        text = el.findElement(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/content']")).getText().trim();
                    } catch (Exception ignored) {
                    }
                    try {
                        // ✅ 新版适配：时间 id 由 egj 改为 e4t
                        time = el.findElement(By.xpath(TIME_NODE)).getText().trim();
                    } catch (Exception ignored) {
                    }

                    try {
                        replyTo = el.findElement(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/02w']")).getText().trim();
                    } catch (Exception ignored) { }
                    if (!text.isEmpty()) {
                        String key = commentKey(nickname, text, time, replyTo);


                        if (!existingComments.contains(key)) {
                            Map<String, Object> commentMap = new HashMap<>();
                            commentMap.put("id", commentsList.size());
                            commentMap.put("text", text);
                            commentMap.put("source_nickname", nickname);
                            commentMap.put("time", time);
                            commentMap.put("replyTo", replyTo);
                            commentMap.put("observed_at", java.time.Instant.now().toString());

                            // ==============================
                            // ⭐ 点击头像 → 抓用户主页信息（同人去重 + 单视频上限）
                            // ==============================
                            Map<String, Object> userInfo = profileCommenter(
                                    type, accountName, uid, el, nickname, devId);

                            // 你要的两个字段
                            commentMap.put("nickname", userInfo.getOrDefault("nickname", nickname)); // 用户真实昵称覆盖评论昵称
                            commentMap.put("touxiang", userInfo.getOrDefault("touxiang", ""));

                            // 如果你后续要分析用户，也可以带上
                            commentMap.put("user_uid", userInfo.getOrDefault("id", ""));
                            commentMap.put("fans_count", userInfo.getOrDefault("fans_count", ""));
                            commentMap.put("works_count", userInfo.getOrDefault("works_count", ""));
                            commentMap.put("region", userInfo.getOrDefault("region", ""));
                            commentMap.put("follow_count", userInfo.getOrDefault("follow_count", ""));
                            commentMap.put("likes_count", userInfo.getOrDefault("likes_count", ""));


                            commentMap.put("zhuye", userInfo.getOrDefault("zhuye", ""));
                            commentMap.put("signature", userInfo.getOrDefault("signature", ""));
                            commentMap.put("gender", userInfo.getOrDefault("gender", ""));
                            commentMap.put("age", userInfo.getOrDefault("age", ""));
                            commentMap.put("profile_text", userInfo.getOrDefault("profile_text", ""));
                            commentMap.put("ip_location", userInfo.getOrDefault("ip_location", ""));
                            commentMap.put("real_name", userInfo.getOrDefault("real_name", ""));



                            commentsList.add(commentMap);
                            existingComments.add(key);
                            hasNewThisScroll = true;
                        }

                    }
                }

                // ----------------------------------------
                // 2. 展开回复 & 抓取子回复
                // ----------------------------------------
                boolean hasExpand = true;
                Set<String> clickedExpandNodes = new HashSet<>();

                int expandRounds = 0;
                while (hasExpand && expandRounds++ < 20 && commentsList.size() < commentLimit) {
                    ensureActive();
                    yieldIfWaiting(devId, started);
                    hasExpand = false;

                    try {
                        // ✅ 新版适配：展开按钮 id 3f7 已失效，改为纯文本/desc 匹配（"展开回复"等）
                        String[] EXPAND_REPLY_XPATHS = {
                                "//*[contains(@text,'展开') and contains(@text,'回复')]",
                                "//*[contains(@content-desc,'展开') and contains(@content-desc,'回复')]"
                        };


                        for (String xpath : EXPAND_REPLY_XPATHS) {
                            List<MobileElement> expandBtns = driver.findElements(By.xpath(xpath));

                            for (MobileElement expandBtn : expandBtns) {
                                try {
                                    if (!expandBtn.isDisplayed()) continue;

                                    // 防止重复点击
                                    String pos = expandBtn.getCenter().toString();
                                    if (clickedExpandNodes.contains(pos)) continue;

                                    expandBtn.click();
                                    Thread.sleep(500);

                                    clickedExpandNodes.add(pos);
                                    hasExpand = true;
                                    // A click alone is not evidence of new comments.

                                } catch (Exception ignore2) {
                                }
                            }
                        }


                        String[] FOLDED_REPLY_XPATHS = {

                                // ① 直接匹配文本（不要求 clickable）
                                "//*[contains(@text,'已折叠部分评论')]",

                                // ② 匹配父节点（TextView 的外层 FrameLayout / LinearLayout）
                                "//*[contains(@text,'已折叠部分评论')]/..",

                                // ③ 「展开更多评论」
                                "//*[contains(@text,'展开更多评论')]",

                                // ④ 抖音常见的继续往下按钮
                                "//*[contains(@text,'继续往下')]",
                                "//*[contains(@content-desc,'继续往下')]",
                                "//android.widget.Button[contains(@content-desc,'展开')]"
                        };

                        // ================================
                        // 第二步：处理「已折叠部分评论/继续往下」展开按钮
                        // ================================
                        for (String xpath : FOLDED_REPLY_XPATHS) {
                            List<MobileElement> foldedBtns = driver.findElements(By.xpath(xpath));

                            for (MobileElement btn : foldedBtns) {
                                try {
//                                    // 不可见 → 跳过
//                                    if (!btn.isDisplayed()) continue;
//
//                                    // 真实点击对象应该是可以点击的父节点
//                                    MobileElement clickableNode = btn;
//                                    if (!btn.isEnabled() || !btn.getAttribute("clickable").equals("true")) {
//                                        // 找父节点
//                                        try {
//                                            clickableNode = btn.findElement(By.xpath(".."));
//                                        } catch(Exception ignored) {}
//                                    }
//
//                                    // 父节点仍然不可点击 → 跳过
//                                    if (!clickableNode.getAttribute("clickable").equals("true")) continue;
//
//                                    String pos = clickableNode.getCenter().toString();
//                                    if (clickedExpandNodes.contains(pos)) continue;

                                    // 执行点击
//                                    clickableNode.click();
//                                    Thread.sleep(500);
//
//                                    clickedExpandNodes.add(pos);
//                                    hasExpand = true;
//                                    // A click alone is not evidence of new comments.

                                    if (!btn.isDisplayed()) continue;

                                    // 防止重复点击
                                    String pos = btn.getCenter().toString();
                                    if (clickedExpandNodes.contains(pos)) continue;

                                    btn.click();
                                    Thread.sleep(500);

                                    clickedExpandNodes.add(pos);
                                    hasExpand = true;
                                    // A click alone is not evidence of new comments.

                                } catch (Exception ignore2) {
                                }
                            }
                        }

                        // ================================
                        // 抓取全部子回复（新版与主评论共用 flq 容器）
                        // ================================
                        // ✅ 新版适配：子回复容器 e1 已失效，新版回复与主评论共用 flq 容器；
                        //    取全部 flq 后按 bounds 减去已抓取的主评论，剩余即为展开后的子回复
                        List<MobileElement> replyElements = commentRows();

                        for (int replyIndex = 0; replyIndex < replyElements.size() && commentsList.size() < commentLimit; replyIndex++) {
                            ensureActive();
                            yieldIfWaiting(devId, started);
                            List<MobileElement> currentRows = commentRows();
                            if (replyIndex >= currentRows.size()) break;
                            MobileElement replyEl = currentRows.get(replyIndex);

                            String rNickname = "", rText = "", rTime = "", rReplyTo = "";

                            try {
                                rNickname = replyEl.findElement(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/title']")).getText().trim();
                            } catch (Exception ignored) {
                            }

                            try {
                                rText = replyEl.findElement(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/content']")).getText().trim();
                            } catch (Exception ignored) {
                            }

                            // ✅ 新版页面暂未发现 02w 节点，找不到时保持空字符串，不影响其他字段
                            try {
                                rReplyTo = replyEl.findElement(By.xpath(".//*[@resource-id='com.ss.android.ugc.aweme:id/02w']")).getText().trim();
                            } catch (Exception ignored) {
                            }

                            try {
                                // ✅ 新版适配：时间 id 由 egj 改为 e4t
                                rTime = replyEl.findElement(By.xpath(TIME_NODE)).getText().trim();
                            } catch (Exception ignored) {
                            }

                            if (rText.isEmpty()) continue;

                            // 回复的查重逻辑
//                            String key = rNickname + rReplyTo + rText;
//                            String viewPos = replyEl.getCenter().toString();
//                            String key = "REPLY|" + rNickname + "|"  + rText + "|" + viewPos;
// ================= 子评论抓取 =================
                            String tempKey = commentKey(rNickname, rText, rTime, rReplyTo);
                            if (seenRepliesThisScroll.contains(tempKey)
                                    || existingComments.contains(tempKey)) continue;

// ⭐ 先抓用户主页信息（同人去重 + 单视频上限）
                            Map<String, Object> userInfo = profileCommenter(
                                    type, accountName, uid, replyEl, rNickname, devId);

// 用户唯一ID（核心）
                            String userUid = String.valueOf(userInfo.getOrDefault("id", ""));

// ================= 真正唯一Key =================
                            String key = tempKey;

// 已存在则跳过
                            if (existingComments.contains(key)) continue;

                            Map<String, Object> replyMap = new HashMap<>();
                            replyMap.put("id", commentsList.size());

// 用主页真实昵称覆盖评论区昵称
                            replyMap.put("nickname", userInfo.getOrDefault("nickname", rNickname));
                            replyMap.put("replyTo", rReplyTo);
                            replyMap.put("text", rText);
                            replyMap.put("source_nickname", rNickname);
                            replyMap.put("time", rTime);
                            replyMap.put("observed_at", java.time.Instant.now().toString());

// 头像
                            replyMap.put("touxiang", userInfo.getOrDefault("touxiang", ""));

// 用户信息
                            replyMap.put("user_uid", userUid);
                            replyMap.put("fans_count", userInfo.getOrDefault("fans_count", ""));
                            replyMap.put("works_count", userInfo.getOrDefault("works_count", ""));
                            replyMap.put("region", userInfo.getOrDefault("region", ""));
                            replyMap.put("follow_count", userInfo.getOrDefault("follow_count", ""));
                            replyMap.put("likes_count", userInfo.getOrDefault("likes_count", ""));


                            replyMap.put("zhuye", userInfo.getOrDefault("zhuye", ""));
                            replyMap.put("signature", userInfo.getOrDefault("signature", ""));
                            replyMap.put("gender", userInfo.getOrDefault("gender", ""));
                            replyMap.put("age", userInfo.getOrDefault("age", ""));
                            replyMap.put("profile_text", userInfo.getOrDefault("profile_text", ""));
                            replyMap.put("ip_location", userInfo.getOrDefault("ip_location", ""));
                            replyMap.put("real_name", userInfo.getOrDefault("real_name", ""));



                            commentsList.add(replyMap);
                            existingComments.add(key);
                            seenRepliesThisScroll.add(tempKey);

                            hasNewThisScroll = true;
                        }

                    } catch (Exception e) {
                        if (e instanceof YieldComments || e instanceof DouyinTaskService.ProfileStorageException
                                || Thread.currentThread().isInterrupted() || !onCommentPanel()) throw e;
                        LOG.log(java.util.logging.Level.WARNING, "展开回复失败 video=" + uid, e);
                    }
                }
                commentsFile = saveCheckpoint(videosDir, uid, devId, totalComments, commentsList, false, stallRounds);
                LOG.info("评论进度 video=" + uid + " page=" + scrollCount + " collected=" + commentsList.size() + " expected=" + totalComments);
                if ((totalComments > 0 && commentsList.size() >= totalComments) || (totalComments == 0 && commentRows().isEmpty())) { complete = true; break; }
                // ✅ 一屏没新增时先确认"还在评论区"。点评论者头像跳主页失败会把页面留在别人主页上，
                //    这时继续滑只是空滚：实测 page154→163 一直停在同一个评论者主页，collected 卡在 264，
                //    最后被误判成"滚动停滞"，这条视频的评论就这么整轮丢了。
                if (!hasNewThisScroll && (commentElements.isEmpty() || !viewportChanged) && !onCommentPanel()) {
                    String where = describePage();
                    if (restoreCommentPanel()) {
                        LOG.info("本屏离开了评论区（当前页面=" + where + "），已恢复面板继续采集 video=" + uid);
                        noNewCount = 0;
                        previousViewport = "";
                        scrollCount++;
                        continue;
                    }
                    // 只有"这一轮一条新增都没有还丢了面板"才计一轮停滞，避免同一个视频被无限重跑；
                    // 本轮有推进就只保留断点，下一轮从这里接着采。
                    boolean advanced = commentsList.size() > resumedCount;
                    if (!advanced) stallRounds++;
                    saveCommentDiag("comment_panel_lost", uid);
                    throw new CommentPanelLostException("滚动途中评论区面板丢失且无法恢复（当前页面=" + where
                            + "，本轮新增=" + (commentsList.size() - resumedCount) + "）");
                }
                noNewCount = hasNewThisScroll || viewportChanged ? 0 : noNewCount + 1;
                // 滚了几屏都没新内容时，先看看是不是有"查看更多/展开更多"这类按钮挡着：
                // 抖音评论区到一定条数会折叠，需要点一次才继续加载，纯靠滑是滑不出来的。
                if (noNewCount == 4 && !loadMoreTried) {
                    loadMoreTried = true;
                    if (tryTapLoadMore()) {
                        LOG.info("评论区出现\u201c查看更多\u201d，已点击继续加载 video=" + uid);
                        noNewCount = 0;
                    }
                }
                if (noNewCount >= STALL_LIMIT) {
                    // 滚不动且一直没新评论，可能是两种完全不同的情况：
                    //   ① 真的到底了（抖音角标包含折叠/已删除/仅好友可见的评论，条目数本来就少于角标）；
                    //   ② 列表被卡住/滑动没生效（这时绝不能算完成，否则断点被标成 complete，
                    //      这个视频就永久停在十几条——用户看到的就是这个现象）。
                    // 只有"已接近角标数量"才按到底处理；否则记为停滞，保留断点下一轮续采。
                    boolean nearExpected = totalComments <= 0
                            || commentsList.size() >= Math.max(1, totalComments * 9 / 10);
                    if (!commentsList.isEmpty() && nearExpected && onCommentPanel()) {
                        complete = true;
                        LOG.info("评论区已到底（连续 " + STALL_LIMIT + " 屏无新增），本轮评论采集完成 video=" + uid
                                + " collected=" + commentsList.size() + " expected=" + totalComments);
                        System.out.println(">>> 已到底部，停止滚动");
                    } else {
                        stallRounds++;
                        // 留存滚动停滞时的页面源码：这是"评论停在几百条推不动"的唯一现场证据。
                        // 日志里同时打出"现在停在哪一页"——真卡在别人主页时，光看 collected 是看不出来的。
                        saveCommentDiag("comment_stall", uid);
                        String where = describePage();
                        if (stallRounds >= STALL_ROUNDS_LIMIT) {
                            // 连续多轮都推不动，接受现状，避免同一视频被无限重跑。
                            complete = !commentsList.isEmpty();
                            LOG.warning("评论连续 " + stallRounds + " 轮停滞，接受已采结果 video=" + uid
                                    + " collected=" + commentsList.size() + " expected=" + totalComments
                                    + " 当前页面=" + where);
                        } else {
                            LOG.warning("评论滚动停滞（第 " + stallRounds + " 轮），保留断点下一轮续采 video=" + uid
                                    + " collected=" + commentsList.size() + " expected=" + totalComments
                                    + " 当前页面=" + where);
                        }
                    }
                    break;
                }

                // ---------------------------------------------------
                // 3. 判断是否到底（"暂时没有更多了" 仍可匹配）
                // ---------------------------------------------------
                try {
                    List<MobileElement> endTips = driver.findElements(By.xpath(END_TIPS_XPATH));

                    if (!endTips.isEmpty()) {
                        // 只认"短文案"型提示：评论正文里偶尔也会出现"没有更多"这类字眼，
                        // 早先的 XPath 只排除了 content 节点，仍可能命中较长的文本节点。
                        String tipText = matchedEndTip(endTips);
                        if (tipText == null) {
                            // 命中的不是底部提示，继续往下滚。
                        } else if (totalComments > 100 && commentsList.size() < totalComments / 5) {
                            // 与角标数量严重不符（不足 1/5）：多半是中途渲染出来的提示，
                            // 不能当成完成，否则"只采到十几条"会被永久固化。
                            stallRounds++;
                            saveCommentDiag("comment_endtip_short", uid);
                            LOG.warning("检测到底部提示（" + tipText + "）但已采数量严重偏少，按停滞处理 video=" + uid
                                    + " collected=" + commentsList.size() + " expected=" + totalComments
                                    + " stall=" + stallRounds);
                            complete = stallRounds >= STALL_ROUNDS_LIMIT && !commentsList.isEmpty();
                            break;
                        } else {
                            if (totalComments > 0 && commentsList.size() < totalComments * 9 / 10) {
                                // 抖音角标含折叠/已删除/仅好友可见的评论，条目数常少于角标；
                                // 但差得太多时留一份现场，便于确认是真到底还是列表被截断。
                                saveCommentDiag("comment_endtip", uid);
                            }
                            complete = !commentsList.isEmpty() || totalComments == 0;
                            LOG.info("识别到评论区底部提示（" + tipText + "），停止滚动 video=" + uid
                                    + " collected=" + commentsList.size() + " expected=" + totalComments);
                            System.out.println(">>> 已到底部，停止滚动");
                            break;
                        }
                    }
                } catch (Exception ignore) {
                }

                // ======================
                // 4. 滑动加载更多
                // ✅ 新版40.9.0：评论面板只占下半屏（约从 y=45% 起），滑动必须完全在面板区域内，
                //    且距离要够长，否则列表不滚动、viewport 永远不变
                // ======================
                swipeCommentPanel();

                Thread.sleep(1500);
                scrollCount++;
            }


            if (scrollCount >= maxScrolls) {
                LOG.warning("评论滑动达到物理上限 " + maxScrolls + " 屏，接受当前结果 video=" + uid
                        + " collected=" + commentsList.size());
            }

            if (commentsList.size() >= commentLimit) {
                LOG.info("达到每视频评论采集上限 " + commentLimit + " 条（封顶 2000），本条按完成处理 video=" + uid);
                // 已达上限就是本轮能采到的全部，标记完成，避免下轮又从头重滚一遍。
                complete = true;
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            deferred = e instanceof YieldComments;
            if (deferred) {
                LOG.info("评论本轮达到 " + commentSessionMinutes + " 分钟预算，保存断点让出 video=" + uid + " collected=" + commentsList.size());
            } else if (e instanceof DouyinNotReadyException) {
                // 无障碍连续读不到界面：设备侧卡死，必须冒到服务层做 force-stop + 重启，
                // 留在这里只会继续在同一个卡死进程上空转。
                throw (DouyinNotReadyException) e;
            } else if (e instanceof CommentPanelLostException) {
                // 面板丢了、找不回来：不是"评论采完了"，也不是"列表推不动"。保留断点让下一轮续采，
                // 但要把"停在别人的主页上"这层真实原因写进日志，否则只会看到"只采了 264 条"。
                LOG.warning("评论区面板丢失，本视频评论保留断点下一轮续采 video=" + uid
                        + " collected=" + commentsList.size() + " 原因=" + e.getMessage());
            } else if (UiReadGuard.isUnreadable(e)) {
                // 偶发读不到（主线程被渲染占住）：不是评论采不完，是这一屏读不到。
                // 保留断点，下一轮从这里续采，不要按"采集失败"记 SEVERE 把整段日志刷成红色。
                LOG.warning("界面暂时读不到，本视频评论保留断点下一轮续采 video=" + uid
                        + " collected=" + commentsList.size() + " 原因=" + e.getMessage());
            } else {
                LOG.log(java.util.logging.Level.SEVERE, "评论采集中断 video=" + uid + " collected=" + commentsList.size(), e);
            }
            complete = false;
        } finally {
            try {
                if (checkpointLoaded) {
                    commentsFile = saveCheckpoint(videosDir, uid, devId, totalComments, commentsList, complete, stallRounds);
                }
            } catch (IOException e) {
                complete = false;
                deferred = false;
                LOG.log(java.util.logging.Level.SEVERE, "保存评论断点失败 video=" + uid, e);
            }
            if (opened) {
                try {
                    if (!onCommentPanel()) {
                        // 抓取途中点过评论者头像、或被系统权限弹窗遮挡时，收尾这一刻面板可能已经不可见。
                        // 这里只做清理（点掉弹窗），不再把 complete 改回 false：
                        // 退出是否干净与"评论是否抓完"是两件事，混在一起会把已经滚到"没有更多了"的一轮
                        // 判成未采完，整轮中止、同一个视频被反复重跑。
                        SystemDialogGuard.dismiss(driver);
                    }
                    if (!onCommentPanel()) {
                        // 停在评论者主页上直接退出，等于把"多出来的一层页面"甩给调用方：
                        // 2026-12-08 现场就是这里被跳过返回，随后 ensureVideoDetailPage 连按两次 back 才回到
                        // 详情页，作品网格的位置全丢，下滑还在同一条视频上原地打转，最后被判成"主页只有 1 条作品"，
                        // 6 条目标只采了 1 条就收工。所以退出前必须先把面板找回来。
                        if (restoreCommentPanel()) {
                            LOG.info("退出前已找回评论区面板（当前页面=" + describePage() + "） video=" + uid);
                        }
                    }
                    if (onCommentPanel()) {
                        driver.navigate().back();
                    } else {
                        LOG.warning("退出评论区时面板不可见，跳过返回（保持当前页面） video=" + uid
                                + " 当前页面=" + describePage());
                    }
                } catch (Exception e) {
                    LOG.log(java.util.logging.Level.WARNING, "退出评论区失败 video=" + uid, e);
                }
            }
        }
        Map<String, Object> result = new HashMap<>();
        result.put("totalComments", totalComments);
        result.put("comments", commentsList);
        result.put("json_path", commentsFile);
        result.put("complete", complete);
        result.put("deferred", deferred);
        return result;
    }
}
