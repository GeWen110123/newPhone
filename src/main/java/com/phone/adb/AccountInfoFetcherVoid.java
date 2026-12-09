package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.common.constant.Constants;
import com.phone.common.utils.StringUtils;
import com.phone.module.domain.Account;
import com.phone.module.domain.AddressVideo;
import com.phone.module.domain.Video;
import com.phone.module.mapper.VideoMapper;
import com.phone.module.service.*;
import io.appium.java_client.AppiumDriver;
import io.appium.java_client.MobileElement;
import io.appium.java_client.TouchAction;
import io.appium.java_client.android.AndroidDriver;
import io.appium.java_client.touch.WaitOptions;
import io.appium.java_client.touch.offset.PointOption;
import org.apache.commons.codec.digest.DigestUtils;
import org.openqa.selenium.By;
import org.openqa.selenium.Rectangle;
import org.openqa.selenium.interactions.Pause;
import org.openqa.selenium.interactions.PointerInput;
import org.openqa.selenium.interactions.Sequence;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ⭐⭐⭐
 * 抖音账号作品采集器（录制视频、解析统计数据、抓取评论）
 * — 全程基于 Appium + ADB —
 * — 所有方法逻辑保持原样，仅进行排版/注释整理 —
 * ⭐⭐⭐
 */
public class AccountInfoFetcherVoid {

    /** 单条视频最长录屏秒数，防止时长解析异常时无限录下去。 */
    private static final int MAX_RECORD_SECONDS = 900;

    /**
     * 一轮采集最多处理多少条视频后才让出设备。
     *
     * <p>原先是"处理完一条视频就 return"（评论 deferred 或队列有任务时），
     * 表现为"抓到一条作品就结束"。改成按条数/时长双预算，一轮可以连续下滑采多条。</p>
     */
    private static final int BATCH_MAX_VIDEOS = intSetting("DOUYIN_BATCH_MAX_VIDEOS", 10);

    /** 单轮采集时间上限（分钟），防止一条大账号把设备占住几个小时。 */
    private static final long BATCH_MAX_MINUTES = longSetting("DOUYIN_BATCH_MINUTES", 30);

    /**
     * 整号一次采完（默认开启）。
     *
     * <p>用户 2026-12-09 明确口径：<b>人员任务的这个人的全部作品必须一次采完，不要断断续续</b>。
     * 之前的表现是"第 4 个视频处理完成"紧接着"本轮已处理 3 条视频，让出设备处理排队任务"，
     * 任务被打回待执行，下一轮又从主页第一格重新开始——用户看到的就是永远采不完。</p>
     *
     * <p>开启后本轮不再按「10 条 / 30 分钟 / 队列有任务」三种条件中途退出，
     * 一直把作品滑到底（或解析到的作品数）才收工。评论仍按单视频上限 2000 条采到断点为止。</p>
     *
     * <p>关掉（{@code DOUYIN_FULL_ACCOUNT_PASS=false}）则退回旧行为：按条数/时长让出设备，
     * 适合多账号排队、需要在账号之间轮转的场景。</p>
     */
    private static final boolean FULL_ACCOUNT_PASS = boolSetting("DOUYIN_FULL_ACCOUNT_PASS", true);

    /** 整号模式下的作品数兜底上限：主页作品数解析失败时用它，避免沿用旧默认 100 条被截断。 */
    private static final int FULL_ACCOUNT_MAX_VIDEOS = intSetting("DOUYIN_FULL_ACCOUNT_MAX_VIDEOS", 1000);

    /**
     * 「前六条」任务单轮时间上限（分钟）。
     *
     * <p>默认 0 = <b>不限制</b>（用户 2026-12-08 口径：前六条要一次采完，评论也不做时间限制）。
     * 正常 6 条视频 25~40 分钟，但评论采到底后单条可能 1~2 小时，任何固定分钟数都会在中途截断，
     * 任务回待执行、下一轮重新搜索，白烧搜索配额。需要兜底时设成正数即可。</p>
     */
    private static final long FIRST_SIX_MINUTES = longSetting("DOUYIN_FIRST_SIX_MINUTES", 0);

    /**
     * "前六条"任务的账号级累计上限。
     *
     * <p>必须跨轮次累计：每轮都重新从主页第一格点进去，命中哪条作品取决于当时的置顶/排序，
     * 只按"本轮 6 次循环"限制会让同一账号越采越多（实测有账号攒到 20 条）。</p>
     */
    private static final int FIRST_SIX_LIMIT = intSetting("DOUYIN_FIRST_SIX_LIMIT", 6);

    /**
     * 没勾"前六条"的账号任务是否也按 6 条封顶。
     *
     * <p>业务口径（用户 2026-12-07 明确）：地址获取的任务不受限制；
     * 人员获取的任务里，**带"前六条"标签的才只采 6 条**视频及其评论等数据。
     * 所以这里默认 false：没标签就不封顶，避免误伤"全量采集"的账号。
     * 想统一收紧时设 DOUYIN_FIRST_SIX_DEFAULT_ON=true 即可。</p>
     */
    private static final boolean FIRST_SIX_DEFAULT_ON = boolSetting("DOUYIN_FIRST_SIX_DEFAULT_ON", false);

    private static int intSetting(String name, int fallback) {
        String value = setting(name);
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long longSetting(String name, long fallback) {
        String value = setting(name);
        try {
            return value == null || value.isBlank() ? fallback : Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean boolSetting(String name, boolean fallback) {
        String value = setting(name);
        if (value == null || value.isBlank()) return fallback;
        String v = value.trim().toLowerCase();
        if ("true".equals(v) || "1".equals(v) || "yes".equals(v) || "on".equals(v)) return true;
        if ("false".equals(v) || "0".equals(v) || "no".equals(v) || "off".equals(v)) return false;
        return fallback;
    }

    private static String setting(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) value = System.getenv(name);
        return value;
    }

    /**
     * 详情页"发布时间"节点。39.3.0 起为作者名后的 "· 05月20日"，content-desc 是 "发布时间：05月20日"；
     * 旧版是 android:id/bxh。
     */
    static final String[] PUBLISH_TIME_XPATHS = {
            "//*[starts-with(@content-desc,'发布时间')]",
            "//*[contains(@content-desc,'发布时间')]",
            "//*[@resource-id='com.ss.android.ugc.aweme:id/4m9']"
    };

    private final AppiumDriver<MobileElement> driver;
    private final Logger logger = Logger.getLogger(AccountInfoFetcherVoid.class.getName());

    private final String videoOutputFolder = DouyinPathUtils.resolve("video");
    private final String screenshotFolder = DouyinPathUtils.resolve("images");


    private final IAddressVideoService addressVideoService;
    private final IVideoService videoService;

    private final DouyinTaskService douyinTaskService;

    private final IAccountContentService accountContentService;
    private final IAddressAccountContentService addressAccountContentService;
    private final IAccountService accountService;

    public AccountInfoFetcherVoid(AppiumDriver<MobileElement> driver,
                                  IVideoService videoService,
                                  IAddressVideoService addressVideoService,
                                  DouyinTaskService douyinTaskService,
                                  IAccountContentService accountContentService,
                                  IAddressAccountContentService addressAccountContentService,
                                  IAccountService accountService
    ) {
        this.driver = driver;
        this.videoService = videoService;
        this.addressVideoService = addressVideoService;
        this.douyinTaskService = douyinTaskService;
        this.accountContentService = accountContentService;
        this.addressAccountContentService = addressAccountContentService;
        this.accountService = accountService;
        try {
            Files.createDirectories(Paths.get(videoOutputFolder));
            Files.createDirectories(Paths.get(screenshotFolder));
        } catch (Exception e) {
            logger.warning("创建输出目录失败: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------
    // 数字字符串清洗工具（1.2w、3k → 12000 / 3000）
    // ---------------------------------------------------------
// ---------------------------------------------------------
//  数字字符串清洗工具（最强版）
// ---------------------------------------------------------
    public static String cleanNumberString(String text) {
        if (text == null) return "0";

        // 去除空格、逗号
        text = text.replace(",", "").trim();

        // 去掉前后的非数字字符（如：点赞1.2w）
        text = text.replaceAll("^[^0-9]+", "");
        text = text.replaceAll("[^0-9a-zA-Z万亿\\.]+$", "");

        try {
            // w / W 处理（默认 *10000）
            if (text.endsWith("w") || text.endsWith("W")) {
                double v = Double.parseDouble(text.substring(0, text.length() - 1));
                return String.valueOf((long) (v * 10000));
            }

            // 万 处理
            if (text.endsWith("万")) {
                double v = Double.parseDouble(text.replace("万", ""));
                return String.valueOf((long) (v * 10000));
            }

            // k / K 处理
            if (text.endsWith("k") || text.endsWith("K")) {
                double v = Double.parseDouble(text.substring(0, text.length() - 1));
                return String.valueOf((long) (v * 1000));
            }

            // 亿 处理
            if (text.endsWith("亿")) {
                double v = Double.parseDouble(text.replace("亿", ""));
                return String.valueOf((long) (v * 100000000));
            }

            // b / B（海外常用 billion）
            if (text.endsWith("b") || text.endsWith("B")) {
                double v = Double.parseDouble(text.substring(0, text.length() - 1));
                return String.valueOf((long) (v * 1000000000));
            }

            // 纯数字
            return String.valueOf(Long.parseLong(text));

        } catch (Exception e) {
            // fallback：保留数字
            String digits = text.replaceAll("\\D", "");
            return digits.isEmpty() ? "0" : digits;
        }
    }

    // ---------------------------------------------------------
    // 页面元素查找封装
    // ---------------------------------------------------------
    private List<MobileElement> findAll(String xpath) {
        try {
            return driver.findElements(By.xpath(xpath));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private Optional<MobileElement> findFirst(String xpath) {
        List<MobileElement> list = findAll(xpath);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    private boolean exists(String xpath) {
        return !findAll(xpath).isEmpty();
    }

    private boolean anyExists(String[] xps) {
        if (xps == null) return false;
        for (String xp : xps)
            if (xp != null && exists(xp)) return true;
        return false;
    }

    private String safeText(MobileElement e) {
        try {
            return Optional.ofNullable(e.getText()).orElse("").trim();
        } catch (Exception ex) {
            try {
                return Optional.ofNullable(e.getAttribute("text")).orElse("").trim();
            } catch (Exception ignore) {
                return "";
            }
        }
    }

    // ---------------------------------------------------------
    // 滑动逻辑 (Appium 滑动 + 统一坐标)
    // ---------------------------------------------------------
    private void swipe(int startX, int startY, int endX, int endY, int durationMs) {
        try {
            PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger1");
            Sequence swipe = new Sequence(finger, 1);

            swipe.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(), startX, startY));
            swipe.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
            swipe.addAction(finger.createPointerMove(Duration.ofMillis(durationMs), PointerInput.Origin.viewport(), endX, endY));
            swipe.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));

            driver.perform(Collections.singletonList(swipe));
            Thread.sleep(200);
        } catch (Exception e) {
            logger.fine("swipe failed: " + e.getMessage());
        }
    }

    private boolean swipeUp() {
        try {
            int w = driver.manage().window().getSize().width;
            int h = driver.manage().window().getSize().height;
            swipe(w / 2, (int) (h * 0.75), w / 2, (int) (h * 0.25), 500);
            return true;
        } catch (Exception e) {
            logger.fine("swipeUp error: " + e.getMessage());
            return false;
        }
    }

    private boolean swipeToNextVideo() {
        // 下滑手势本身没有 UI 反馈，日志里看不见，事后排查"某条视频为什么没往下走"只能靠猜，
        // 所以每次滑动都留一行带时间戳的记录。
        String before = currentVideoSignature();
        boolean ok = swipeUp();
        logger.info(ok ? "下滑到下一条视频（0.75h → 0.25h，500ms）" : "下滑失败，无法继续取下一条视频");
        if (!ok || before.isEmpty()) return ok;
        // ✅ 滑动到位没到位必须验证。页面栈被评论区污染后（收尾停在评论者主页上），
        //    这一次下滑会落在面板/主页上、视频根本没换，而调用方拿到 uid 不变只会得出一句
        //    "已滑回本轮第一条作品，作品已到底"，于是 6 条目标只采 1 条就收工（2026-12-08 现场）。
        //    只在"两侧签名都读得到且完全相同"时补滑一次，读不到就不猜，绝不多滑把视频跳过去。
        String after = currentVideoSignature();
        for (int retry = 0; retry < 1 && !after.isEmpty() && before.equals(after); retry++) {
            logger.warning("下滑后仍是同一条视频（" + before + "），补滑一次");
            if (!swipeUp()) return false;
            after = currentVideoSignature();
        }
        return true;
    }

    /** 当前视频的可比较指纹：优先文案，读不到再退回 uid；两者都读不到就返回空（表示"别猜"）。 */
    private String currentVideoSignature() {
        try {
            MobileElement descEl = null;
            try {
                descEl = driver.findElement(By.id("com.ss.android.ugc.aweme:id/desc"));
            } catch (Exception ignored) {
            }
            String desc = normalize(safeText(descEl));
            if (!desc.isEmpty()) return desc;
            Object uid = getVideoUniqueId().get("uid");
            return uid == null ? "" : uid.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------
    // 页面判断 & 点击进入作品区
    // ---------------------------------------------------------
    private boolean isOnProfilePage() {
        String[] xps = {
                "//*[contains(@resource-id, 'nickname')]",
                "//*[contains(@resource-id, 'user_profile')]",
                "//*[contains(@text, '关注') and contains(@text, '粉丝')]",
                "//*[contains(@text, '获赞')]"
        };
        if (anyExists(xps)) return true;
        // 兜底：新版主页 UI 混淆/时序问题导致 XPath 未命中时，用页面源码文本判断
        try {
            String src = driver.getPageSource();
            return src != null && src.contains("粉丝") && src.contains("作品");
        } catch (Exception e) {
            return false;
        }
    }


    private boolean enterAuthorProfile() {
        String[] authorXpaths = {
                // 新版详情页：作者名仍在 title，但必须限定 @ 开头。
                "//android.widget.TextView[@resource-id='com.ss.android.ugc.aweme:id/title' and starts-with(@text,'@')]",
                // 搜索/地址视频流新版：作者名使用混淆 resource-id -+
                "//*[@resource-id='com.ss.android.ugc.aweme:id/-+' and string-length(@text)>0]",
                "//*[contains(@resource-id,'nickname') and string-length(@text)>0]",
                // 作者名文本没暴露时，点击可点击头像也能进入主页。
                "//*[@resource-id='com.ss.android.ugc.aweme:id/user_avatar' and @clickable='true']",
                // 720x1600 新版详情页：头像以 content-desc='用户头像' 暴露（与搜索页一致）
                "//*[@content-desc='用户头像' and @clickable='true']",
                "//*[@content-desc='用户头像']",
                "//*[contains(@content-desc,'@') and @clickable='true']"
        };

        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            for (String xpath : authorXpaths) {
                for (MobileElement element : findAll(xpath)) {
                    try {
                        if (!element.isDisplayed()) {
                            continue;
                        }
                        String text = normalize(safeText(element));
                        logger.info("尝试进入作者主页，定位方式: " + xpath + ", 文本: " + text);
                        tapCenter(element);
                        Thread.sleep(500);
                        return true;
                    } catch (Exception ignored) {
                        // 当前节点可能在抖音重绘时失效，继续尝试下一种定位。
                    }
                }
            }

            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        // 720x1600 新版详情页：作者名/头像由 canvas 绘制，XML 无节点（诊断确认无 @xxx/user_avatar），
        // 按详情页左上角作者头像坐标兜底点击，并用主页骨架校验是否真的进入。
        try {
            int sw = driver.manage().window().getSize().width;
            int sh = driver.manage().window().getSize().height;
            int avatarX = (int) (sw * 0.07);
            int avatarY = (int) (sh * 0.045);
            logger.info("作者节点未暴露，坐标兜底点击详情页左上角头像 (" + avatarX + "," + avatarY + ")");
            tapCenterByCoordinate(avatarX, avatarY);
            Thread.sleep(2500);
            if (waitUntilProfilePage()) {
                logger.info("坐标兜底进入作者主页成功");
                return true;
            }
        } catch (Exception ignored) {
        }
        logger.warning("enterAuthorProfile failed: 未找到作者名称/头像定位节点");
        saveProfileDiag("no_author_entry");
        return false;
    }

    /**
     * 关键定位失败时留存页面源码，便于离线分析 720x1600 新版布局（前缀区分失败点）。
     */
    private void saveProfileDiag(String prefix) {
        try {
            String dir = DouyinPathUtils.resolve("videosDir");
            String dump = driver.getPageSource();
            java.nio.file.Path diag = java.nio.file.Paths.get(dir,
                    prefix + "_" + System.currentTimeMillis() + ".xml");
            byte[] bytes = dump == null ? new byte[0]
                    : dump.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(diag, bytes);
            logger.warning("页面诊断源码已留存: " + diag);
        } catch (Exception diagEx) {
            logger.warning("留存诊断源码失败: " + diagEx.getMessage());
        }
    }

    private boolean waitUntilProfilePage() {
        long end = System.currentTimeMillis() + 8000;

        while (System.currentTimeMillis() < end) {
            boolean inProfile = !driver.findElements(
                    By.xpath("//*[contains(@text,'作品') or contains(@text,'粉丝')]")
            ).isEmpty();

            if (inProfile) {
                return true;
            }

            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
        }
        return false;
    }


    private void tapCenter(MobileElement el) {
        Rectangle r = el.getRect();
        int x = r.getX() + r.getWidth() / 2;
        int y = r.getY() + r.getHeight() / 2;

        new TouchAction<>(driver)
                .tap(PointOption.point(x, y))
                .waitAction(WaitOptions.waitOptions(Duration.ofMillis(150)))
                .perform();
    }

    private void tapCenterByCoordinate(int x, int y) {
        new TouchAction<>(driver)
                .tap(PointOption.point(x, y))
                .waitAction(WaitOptions.waitOptions(Duration.ofMillis(150)))
                .perform();
    }
    static final String PROFILE_VIDEO_CARDS = "//*[@resource-id='com.ss.android.ugc.aweme:id/qbt']/parent::*[@resource-id='com.ss.android.ugc.aweme:id/container']";
    // 720x1600 新版主页：作品封面用 qbb(View, clickable=true) + cover(ImageView) 两层，无 qbt 节点。
    static final String PROFILE_COVER_LAYERS = "//*[@resource-id='com.ss.android.ugc.aweme:id/qbb' and @clickable='true']";

    /**
     * 720x1600 主页上滑一次：信息区（简介/橱窗/群聊）更高会把作品网格压到屏幕底部，
     * 上滑后网格完整入屏，便于元素定位与坐标点击。
     */
    private void swipeProfileUp() {
        try {
            int w = driver.manage().window().getSize().width;
            int h = driver.manage().window().getSize().height;
            PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger");
            Sequence swipe = new Sequence(finger, 1);
            swipe.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(), w / 2, (int) (h * 0.80)));
            swipe.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
            swipe.addAction(finger.createPointerMove(Duration.ofMillis(400), PointerInput.Origin.viewport(), w / 2, (int) (h * 0.42)));
            swipe.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
            driver.perform(Arrays.asList(swipe));
            logger.info("主页上滑，让作品网格完整入屏");
            Thread.sleep(1500);
        } catch (Exception e) {
            logger.warning("主页上滑失败: " + e.getMessage());
        }
    }

    /**
     * 主页 tab 栏"作品"入口的候选定位，从最精确到最宽松。
     *
     * <p>之所以要限定 resource-id/clickable/父级，是因为主页统计区也有"作品"两个字
     * （"作品 1251"），直接按 text 命中会点到统计数字上，什么都不会发生。</p>
     */
    static final String[] PROFILE_WORKS_TABS = {
            "//*[@resource-id='com.ss.android.ugc.aweme:id/tab' and @text='作品']",
            "//*[@text='作品' and @clickable='true']",
            "//*[@text='作品']/parent::*[@clickable='true']",
            "//*[@text='作品']/../..[@clickable='true']",
            "//*[@package='com.ss.android.ugc.aweme' and @text='作品']"
    };

    /**
     * 确保主页停在"作品"栏。
     *
     * <p>电商类账号进主页默认会停在"橱窗/商品"栏，此时作品网格根本不会渲染，
     * 后面找封面卡片必然失败（或被橱窗商品顶替）——表现就是"主页看不到作品，
     * 只有橱窗"。按用户口径：进主页先点一下"作品"栏，再点作品。</p>
     *
     * <p>已经能看到作品封面就不点：重复点 tab 会把列表滚回顶部、整片重建卡片，
     * 反而更慢，还可能触发"最新/最热"排序弹窗。</p>
     */
    private void activateWorksTab() {
        try {
            if (!findAll(PROFILE_COVER_LAYERS).isEmpty()) {
                logger.fine("主页已显示作品封面，无需切换\"作品\"栏");
                return;
            }
            if (DouyinOverlayGuard.isMasked(driver)) {
                // 电商号进主页常弹整屏优惠券浮层，盖着 tab 栏时点击会落空
                DouyinOverlayGuard.dismiss(driver);
                Thread.sleep(800);
            }
            int h = driver.manage().window().getSize().height;
            for (String xpath : PROFILE_WORKS_TABS) {
                for (MobileElement tab : findAll(xpath)) {
                    if (!tab.isDisplayed()) continue;
                    Rectangle box = tab.getRect();
                    // 只接受主页中部的 tab 栏，避开顶部导航和底部输入栏
                    if (box.getY() < h * 0.18 || box.getY() > h * 0.72) continue;
                    tab.click();
                    logger.info("主页默认不在\"作品\"栏，已点击\"作品\"tab 切换"
                            + " (y=" + box.getY() + ")");
                    Thread.sleep(2000);
                    return;
                }
            }
            logger.info("主页未找到可点击的\"作品\"tab，按默认布局继续");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.fine("切换\"作品\"tab 失败: " + e.getMessage());
        }
    }

    private boolean clickFirstVideo() {
        try {
            // 先确认停在"作品"栏：默认停在橱窗/商品栏时，作品网格一张都不会渲染
            activateWorksTab();
            // 主页作品区加载慢（尤其模拟器），未找到卡片时先等待重试，再尝试点击"作品"tab 刷新列表
            List<MobileElement> elements = new ArrayList<>();
            boolean sortPopupHandled = false;
            boolean overlayHandled = false;
            for (int wait = 0; wait < 10; wait++) {
                elements = findAll(PROFILE_VIDEO_CARDS);
                if (elements.isEmpty()) elements = findAll("//*[@resource-id='com.ss.android.ugc.aweme:id/container' and @clickable='true']");
                if (elements.isEmpty()) elements = findAll(PROFILE_COVER_LAYERS);
                if (!elements.isEmpty()) break;
                // 电商类账号进主页会弹整屏优惠券浮层，作品网格被盖住时一张都读不到；
                // 先关浮层再重查，别急着走排序弹窗/坐标兜底。
                if (!overlayHandled && DouyinOverlayGuard.isMasked(driver)) {
                    overlayHandled = true;
                    DouyinOverlayGuard.dismiss(driver);
                    continue;
                }
                if (wait >= 2 && !sortPopupHandled) {
                    // 新版主页会自动弹出"最新/最热"作品排序模态弹窗：占据窗口焦点后
                    // PageSource/findElements 只返回弹窗内容，作品卡片完全不可见。
                    // 处理：点"最热"应用排序 → 若弹窗仍在按 back → 仍有点击外部空白。
                    try {
                        List<MobileElement> sortPop = driver.findElementsByXPath(
                                "//*[@text='最热' or @text='最新']");
                        if (!sortPop.isEmpty()) {
                            logger.info("检测到\"最新/最热\"排序弹窗，尝试关闭（点最热→back→点外部）");
                            sortPop.get(0).click();
                            Thread.sleep(1500);
                            if (!driver.findElementsByXPath("//*[@text='最热' or @text='最新']").isEmpty()) {
                                driver.navigate().back();
                                Thread.sleep(1200);
                            }
                            if (!driver.findElementsByXPath("//*[@text='最热' or @text='最新']").isEmpty()) {
                                int w2 = driver.manage().window().getSize().width;
                                int h2 = driver.manage().window().getSize().height;
                                new TouchAction<>(driver)
                                        .tap(PointOption.point(w2 / 2, (int) (h2 * 0.12)))
                                        .perform();
                                Thread.sleep(1200);
                            }
                            sortPopupHandled = true;
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (wait == 4) {
                    // 第 5 次仍无卡片：尝试点击"作品"tab 强制加载作品区
                    try {
                        List<MobileElement> tabs = driver.findElementsByXPath(
                                "//*[@package='com.ss.android.ugc.aweme' and @text='作品']");
                        if (!tabs.isEmpty()) {
                            tabs.get(0).click();
                            logger.info("已点击\"作品\"tab 等待作品区加载");
                        }
                    } catch (Exception ignored) {
                    }
                }
                Thread.sleep(1200);
            }
            // 兜底：若弹窗/窗口焦点导致卡片始终不可见，按 720x1600 新布局处理。
            // 1600 主页信息区（简介/橱窗/群聊）更高，作品网格被压到屏幕底部只露 85px，
            // 直接点坐标会落空：先上滑让网格完整入屏，再重查封面点击层，最后才走坐标候选。
            if (elements.isEmpty()) {
                swipeProfileUp();
                elements = findAll(PROFILE_COVER_LAYERS);
                if (elements.isEmpty()) {
                    elements = findAll("//*[@resource-id='com.ss.android.ugc.aweme:id/container' and @clickable='true']");
                }
                if (!elements.isEmpty()) {
                    logger.info("上滑后重新命中作品卡片 " + elements.size() + " 个");
                }
            }
            if (elements.isEmpty()) {
                int width2 = driver.manage().window().getSize().width;
                int height2 = driver.manage().window().getSize().height;
                int gridX = (int) (width2 * 0.25);
                java.util.List<Integer> candidateYs = new java.util.ArrayList<>();
                try {
                    List<MobileElement> workTabs = driver.findElementsByXPath(
                            "//*[@package='com.ss.android.ugc.aweme' and @text='作品']");
                    if (!workTabs.isEmpty()) {
                        int tabBottom = workTabs.get(0).getRect().getY() + workTabs.get(0).getRect().getHeight();
                        int cardH = (int) (width2 * 0.62);       // 两列网格，卡高约 0.62×格宽
                        candidateYs.add(tabBottom + cardH / 2);
                        logger.info("按\"作品\"Tab位置推算作品网格第一格 y=" + candidateYs.get(0));
                    }
                } catch (Exception ignored) {
                }
                candidateYs.add((int) (height2 * 0.45));
                candidateYs.add((int) (height2 * 0.52));
                candidateYs.add((int) (height2 * 0.60));
                // 不同用户主页信息区高度差异大（无橱窗的用户作品网格可在 0.68h~0.75h）
                candidateYs.add((int) (height2 * 0.68));
                candidateYs.add((int) (height2 * 0.74));
                for (Integer y : candidateYs) {
                    if (y < (int) (height2 * 0.25) || y > (int) (height2 * 0.95)) continue;
                    logger.info("作品卡片仍不可见，尝试点击作品网格坐标 (" + gridX + "," + y + ")");
                    tapCenterByCoordinate(gridX, y);
                    for (int attempt = 0; attempt < 8; attempt++) {
                        ensureCrawlActive();
                        Thread.sleep(500);
                        if (isOnVideoDetailPage()) {
                            logger.info("已进入第一个人员作品详情页(坐标兜底)"
                                    + " (" + gridX + "," + y + ")");
                            return true;
                        }
                    }
                }
                logger.warning("坐标兜底点击后未进入视频详情页");
                DouyinAppCrashedException.check(driver, "作品网格坐标兜底");
                saveProfileDiag("no_video_grid");
                return false;
            }
            int width = driver.manage().window().getSize().width;
            int height = driver.manage().window().getSize().height;
            for (MobileElement element : elements) {
                if (!element.isDisplayed()) continue;
                Rectangle box = element.getRect();
                // Exclude full-screen overlays and header/avatar containers sharing the same ID.
                // 高度下限放宽到 3%（1600 下作品网格常被底部截断，qbb 层仅可见 85px）。
                if (box.getWidth() < width * 0.15 || box.getWidth() > width * 0.65
                        || box.getHeight() < height * 0.03 || box.getY() < height * 0.2
                        || box.getY() >= height) continue;
                tapCenter(element);
                for (int attempt = 0; attempt < 8; attempt++) {
                    ensureCrawlActive();
                    Thread.sleep(500);
                    if (isOnVideoDetailPage()) {
                        logger.info("已进入第一个人员作品详情页");
                        return true;
                    }
                }
                logger.warning("作品卡片点击后未进入视频详情页");
                return false;
            }
            logger.warning("未找到可见的人员作品卡片");
            DouyinAppCrashedException.check(driver, "定位主页作品卡片");
            // 留存主页源码便于离线诊断（同 no_comment_entry 机制）
            try {
                String dir = DouyinPathUtils.resolve("videosDir");
                String dump = driver.getPageSource();
                java.nio.file.Files.write(java.nio.file.Paths.get(dir,
                        "no_profile_cards_" + System.currentTimeMillis() + ".xml"),
                        dump.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception diagEx) {
                logger.warning("留存主页诊断源码失败: " + diagEx.getMessage());
            }
            return false;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (e instanceof DouyinAppCrashedException) throw (DouyinAppCrashedException) e;
            logger.log(java.util.logging.Level.WARNING, "点击人员第一个作品失败", e);
            return false;
        }
    }


    private boolean goVideoList() {
        // 新版地点内容页可能已经直接打开第一条内容，页面计数器显示为“1/125”。
        // 此时不应再寻找旧版视频卡片，也不能返回上一页。
        if (isOnVideoDetailPage()) {
            logger.info("当前已在地点内容详情页，跳过再次点击视频卡片");
            return true;
        }

        String[] videoXpaths = {
                // 新版地点内容页是 RecyclerView 双列卡片，卡片本身 clickable=false，
                // 但标题/作者 ViewGroup 的 content-desc 可作为点击入口。
                "//*[@resource-id='com.ss.android.ugc.aweme:id/gxr']//*[@content-desc]",
                // 兼容部分版本不暴露 RecyclerView resource-id 的情况。
                "//*[@content-desc]",
                // 旧版地址/搜索结果。
                "//android.view.View[@resource-id='com.ss.android.ugc.aweme:id/rej' and @clickable='true']",
                "//android.widget.LinearLayout[@resource-id='com.ss.android.ugc.aweme:id/dp7' and @clickable='true']",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/rej' and @clickable='true']",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/dp7' and @clickable='true']",
                "//com.lynx.tasm.ui.image.UIImage[@clickable='true']",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/cover']"
        };

        Set<String> seen = new HashSet<>();
        List<MobileElement> candidates = new ArrayList<>();
        for (String xpath : videoXpaths) {
            for (MobileElement element : findAll(xpath)) {
                try {
                    Rectangle rect = element.getRect();
                    int centerY = rect.getY() + rect.getHeight() / 2;
                    String contentDescription = safeContentDescription(element);
                    if (!element.isDisplayed()
                            || rect.getWidth() <= 0
                            || rect.getHeight() <= 0
                            || rect.getY() < 320
                            || rect.getY() + rect.getHeight() > driver.manage().window().getSize().getHeight() - 80
                            || contentDescription.length() < 10) {
                        continue;
                    }

                    String key = rect.getX() + ":" + rect.getY() + ":"
                            + rect.getWidth() + ":" + rect.getHeight();
                    if (seen.add(key)) {
                        candidates.add(element);
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // 新版地点内容页（40.9.0）卡片用混淆 resource-id 且无 content-desc，
        // 上面的 XPath 全部落空。兜底：取 RecyclerView 内可见的、尺寸足够大的
        // 图片/卡片节点（第一行），按坐标点击。
        if (candidates.isEmpty()) {
            logger.info("常规视频卡片XPath落空，尝试RecyclerView卡片兜底定位");
            List<MobileElement> rvCards = new ArrayList<>();
            rvCards.addAll(findAll("//androidx.recyclerview.widget.RecyclerView//android.widget.ImageView"));
            rvCards.addAll(findAll("//androidx.recyclerview.widget.RecyclerView//android.view.ViewGroup[@clickable='true']"));
            int screenH = driver.manage().window().getSize().getHeight();
            for (MobileElement el : rvCards) {
                try {
                    Rectangle rect = el.getRect();
                    if (rect.getWidth() >= 120 && rect.getHeight() >= 120
                            && rect.getY() >= 200 && rect.getY() < screenH - 80
                            && el.isDisplayed()) {
                        candidates.add(el);
                    }
                } catch (Exception ignored) {
                }
            }
            if (!candidates.isEmpty()) {
                candidates.sort((a, b) -> {
                    try {
                        int cmp = Integer.compare(a.getRect().getY(), b.getRect().getY());
                        return cmp != 0 ? cmp : Integer.compare(a.getRect().getX(), b.getRect().getX());
                    } catch (Exception e) {
                        return 0;
                    }
                });
            }
        }

        logger.info("地址视频页找到 " + candidates.size() + " 个视频候选");
        // 以“第一行最左侧”为第一条，而不是简单按 y 排序。
        // 双列卡片的标题 y 坐标可能相差几十像素。
        candidates.sort((left, right) -> {
            try {
                Rectangle l = left.getRect();
                Rectangle r = right.getRect();
                return Integer.compare(l.getY(), r.getY());
            } catch (Exception e) {
                return 0;
            }
        });

        List<MobileElement> firstRow = new ArrayList<>();
        int firstY = Integer.MAX_VALUE;
        for (MobileElement candidate : candidates) {
            try {
                int y = candidate.getRect().getY();
                if (firstY == Integer.MAX_VALUE) firstY = y;
                if (y <= firstY + 180) firstRow.add(candidate);
            } catch (Exception ignored) {
            }
        }
        firstRow.sort((left, right) -> {
            try {
                return Integer.compare(left.getRect().getX(), right.getRect().getX());
            } catch (Exception e) {
                return 0;
            }
        });

        for (MobileElement element : firstRow.isEmpty() ? candidates : firstRow) {
            try {
                Rectangle rect = element.getRect();
                logger.info("尝试点击第一条地点内容: " + rect + ", " + safeContentDescription(element));
                tapCenter(element);

                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline) {
                    if (isOnVideoDetailPage()) {
                        return true;
                    }
                    Thread.sleep(300);
                }

                if (isOnVideoDetailPage()) {
                    return true;
                }
                driver.navigate().back();
                Thread.sleep(800);
            } catch (Exception e) {
                logger.fine("地址视频候选点击失败: " + e.getMessage());
            }
        }

        logger.warning("地址视频页未找到可进入详情页的视频卡片");
        return false;
    }

    /**
     * 地点详情页加载失败的白色半屏面板："网络错误 / 当前无网络，请检查后重试 / 刷新"。
     * 两个特征同时命中才算，避免把视频文案里的"网络错误"当成错误页。
     */
    private boolean isPoiNetworkErrorPage() {
        try {
            boolean error = driver.findElements(By.xpath(
                    "//*[@text='网络错误' or @text='当前无网络，请检查后重试' or contains(@text,'当前无网络')]"))
                    .stream().anyMatch(MobileElement::isDisplayed);
            boolean refresh = driver.findElements(By.xpath("//*[@text='刷新' and @clickable='true']"))
                    .stream().anyMatch(MobileElement::isDisplayed);
            return error && refresh;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 地点页错误面板挡住视频页时，先 back 关掉它。
     *
     * <p>2026-12-08 现场：地点标签点开固定是“网络错误/当前无网络/刷新”，
     * 代码如果直接抛异常，任务会一直重试同一张错误页；先尝试关掉面板，
     * 关掉后通常能回到带地点标签的视频详情页，继续沿视频流采集。</p>
     *
     * @return true 表示当前已经不在错误页
     */
    private boolean dismissPoiNetworkErrorPage() {
        if (!isPoiNetworkErrorPage()) return true;
        try {
            driver.navigate().back();
            Thread.sleep(1000);
            logger.info("已尝试关闭地点页错误面板");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            logger.fine("关闭地点页错误面板失败: " + e.getMessage());
        }
        return !isPoiNetworkErrorPage();
    }

    private boolean isOnVideoDetailPage() {
        // 团购/商品列表页也含 root+返回+RecyclerView，但绝不能当作视频详情页，
        // 否则会把"去抢购"卡片当视频采集，UID 全空。优先排除。
        if (exists("//*[@content-desc='去抢购']")
                || exists("//*[contains(@text,'团购') and contains(@text,'搜索')]")) {
            return false;
        }

        // 40.9.0 新版详情页：root 容器 + "收藏"/"返回" content-desc，视频描述直接挂在
        // content-desc 上（无 desc resource-id）。这类页面必须识别为详情页，否则会
        // 误走"寻找双列视频卡片"分支而卡死。
        if (exists("//*[@resource-id='com.ss.android.ugc.aweme:id/root']")
                && (exists("//*[@content-desc='收藏']") || exists("//*[@content-desc='返回']"))
                && exists("//androidx.recyclerview.widget.RecyclerView")) {
            return true;
        }

        // 新版详情页仍然保留顶部搜索入口 et_search_kw，不能把它作为单独的否定条件。
        // root_layout/guy 是详情页自身的稳定标识，优先级最高。
        if (exists("//*[@resource-id='com.ss.android.ugc.aweme:id/root_layout']")
                || exists("//*[@resource-id='com.ss.android.ugc.aweme:id/guy']")
                // 新版地点内容详情页使用 3ac/3ap 显示当前内容序号，例如 1/125。
                || (exists("//*[@resource-id='com.ss.android.ugc.aweme:id/3ac']")
                && exists("//*[@resource-id='com.ss.android.ugc.aweme:id/3ap']")
                && !exists("//*[@resource-id='com.ss.android.ugc.aweme:id/gxr']"))) {
            return true;
        }

        if (exists("//*[@resource-id='com.ss.android.ugc.aweme:id/et_search_kw']")) {
            return false;
        }

        String[] xps = {
                "//*[@resource-id='com.ss.android.ugc.aweme:id/desc']",
                "//*[contains(@content-desc,'喜欢')]",
                "//*[contains(@content-desc,'评论')]"
        };
        return anyExists(xps);
    }


    // ---------------------------------------------------------
    // 单个视频数据读取：UID/描述/计数
    // ---------------------------------------------------------
    /**
     * UI层视频唯一指纹（非 aweme_id）
     * 规则：author + desc + publishTime → MD5
     */
    /**
     * UI层视频唯一指纹（非 aweme_id）
     * 规则：author + desc + publishTime → MD5
     */
    /** UID 连续为空时留现场：便于区分"还在主页/合集页/详情页没加载完"与选择器失效。 */
    private void saveUidEmptyDiag(String deviceId) {
        try {
            java.nio.file.Path dir = java.nio.file.Paths.get(DouyinPathUtils.resolve("videosDir"));
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Path file = dir.resolve("no_uid_" + deviceId + "_"
                    + System.currentTimeMillis() + ".xml");
            java.nio.file.Files.writeString(file, driver.getPageSource(), StandardCharsets.UTF_8);
            logger.warning("视频页 UID 为空，页面源码已留存: " + file);
        } catch (Exception e) {
            logger.fine("保存 UID 诊断源码失败: " + e.getMessage());
        }
    }

    private Map<String, Object> getVideoUniqueId() {
        Map<String, Object> map = new HashMap<>();
        MobileElement authorEl = null;
        MobileElement descEl = null;
        MobileElement timeEl = null;

        // 抖音升级后 title 不再只承载作者，也可能承载“相关搜索”等标题。
        // 必须优先取文本以 @ 开头的作者节点。
        authorEl = firstAuthorElement();

        try {
            descEl = driver.findElement(
                    By.id("com.ss.android.ugc.aweme:id/desc")
            );
        } catch (Exception ignored) {
        }

        try {
            timeEl = driver.findElement(
                    By.id("com.ss.android.ugc.aweme:id/bxh")
            );
        } catch (Exception ignored) {
        }
        // 39.3.0 把发布时间放在作者后面的 "· 05月20日" 节点上，content-desc 为 "发布时间：05月20日"，
        // 旧版固定 id(bxh) 已不存在。取不到会导致 json_string.rawTime 为空、uid 也随之不稳定。
        if (timeEl == null) {
            for (String xp : PUBLISH_TIME_XPATHS) {
                List<MobileElement> els = findAll(xp);
                if (!els.isEmpty()) {
                    timeEl = els.get(0);
                    break;
                }
            }
        }

        // ---------- author ----------
        String author = normalize(safeText(authorEl));


        // ---------- desc（主来源 + 兜底） ----------
        String desc = normalize(safeText(descEl));
        if (desc.isEmpty()) {
            // 使用你原来的 XPath 兜底方案
            desc = getVideoDescription();
        }

        // ---------- publish time ----------
        String rawTime = normalize(safeText(timeEl));
        // 新版节点文本只有 " · 05月20日"，完整值在 content-desc("发布时间：05月20日")。
        if (!rawTime.contains("发布时间")) {
            String timeDesc = normalize(safeContentDescription(timeEl));
            if (timeDesc.contains("发布时间")) rawTime = timeDesc;
        }
        String publishTime = rawTime;


        if (!rawTime.isEmpty() && rawTime.contains("发布时间")) {
            publishTime = rawTime
                    .replace("发布时间：", "")
                    .split("IP属地")[0]
                    .trim();
        }

        publishTime = normalize(publishTime);

        // ---------- 稳态兜底 ----------
        // 三个关键字段全空，说明页面尚未稳定，不生成 hash
        if (author.isEmpty() && desc.isEmpty() && publishTime.isEmpty()) {
            return new HashMap<>();
        }


        // ---------- 组合唯一键 ----------
        String videoKey = author + "|" + desc + "|" + publishTime;
        String uid = DigestUtils.md5Hex(videoKey);
        map.put("author", author);
        map.put("rawTime", rawTime);
        map.put("uid", uid);
        map.put("desc", desc);

        return map;
    }

    private MobileElement firstAuthorElement() {
        String[] authorXpaths = {
                "//android.widget.TextView[@resource-id='com.ss.android.ugc.aweme:id/title' and starts-with(@text,'@')]",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/-+' and string-length(@text)>0]",
                "//*[contains(@resource-id,'nickname') and string-length(@text)>0]",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/user_avatar' and @clickable='true']"
        };

        for (String xpath : authorXpaths) {
            List<MobileElement> elements = findAll(xpath);
            for (MobileElement element : elements) {
                String text = normalize(safeText(element));
                if (xpath.contains("user_avatar") || !text.isEmpty()) {
                    return element;
                }
            }
        }
        return null;
    }

    private String normalize(String s) {
        if (s == null) return "";
        return s
                .replace('\u200b', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String safeContentDescription(MobileElement element) {
        try {
            String value = element.getAttribute("content-desc");
            if (value == null || value.trim().isEmpty()) {
                value = element.getAttribute("contentDescription");
            }
            return normalize(value);
        } catch (Exception e) {
            return "";
        }
    }


    private String getVideoDescription() {
        String[] xps = {
                "//*[contains(@resource-id,'desc')]",
                "//*[contains(@text,'#')]",
                "//*[contains(@resource-id,'title')]",
                // 新版详情页正文可能是无 resource-id 的 ViewGroup content-desc。
                "//*[string-length(normalize-space(@content-desc)) > 20]"
        };
        for (String xp : xps) {
            List<MobileElement> eles = findAll(xp);
            if (!eles.isEmpty()) {
                logger.fine("description xpath: " + xp);
                return safeText(eles.get(0));
            }
        }
        return "";
    }

    private String getVideoStat(String statType) {
        Map<String, String[]> xpathMap = new HashMap<>();

        xpathMap.put("赞", new String[]{
                // 39.3.0 点赞按钮：content-desc="未点赞，喜欢1224，按钮"（旧版 f9g/f94 已不存在）。
                // 只匹配"喜欢"，评论区单条评论是"赞N,未选中"，不能用"赞"做匹配，否则会读到评论的赞。
                "//*[contains(@content-desc,'喜欢')]",
                "//*[contains(@content-desc,'点赞')]",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/f9g']",
                "//*[@resource-id='com.ss.android.ugc.aweme:id/f94']",
                "//*[contains(@resource-id,'like_count')]"
        });

        xpathMap.put("评论", new String[]{
                "//*[@resource-id='com.ss.android.ugc.aweme:id/d+_']//android.widget.TextView",
                "//*[contains(@content-desc, '评论')]",
                "//*[contains(@resource-id, 'comment')]"
        });

        String[] xpaths = xpathMap.getOrDefault(statType, new String[]{});
        for (String xp : xpaths) {
            List<MobileElement> eles = findAll(xp);
            for (MobileElement e : eles) {
                String text = safeText(e);
                // 抖音新版统计按钮通常没有 text，数字放在 content-desc：
                // 例如“评论15，按钮”。
                if (text == null || text.trim().isEmpty()) {
                    text = safeContentDescription(e);
                }
                if (text != null && text.matches(".*\\d.*")) {
                    logger.fine("stat xpath: " + xp);
                    String value = extractStatNumber(text);
                    if (!"0".equals(value) || text.contains("0")) {
                        logger.info("读取到" + statType + "数量: " + value + "，原始值: " + text);
                        return value;
                    }
                }
            }
        }
        return "评论".equals(statType) ? "" : "0";
    }

    private String extractStatNumber(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "0";
        }

        String value = raw.replaceAll("\\s+", "");
        Matcher compact = Pattern.compile("(\\d+(?:\\.\\d+)?(?:万|亿|[kK]))").matcher(value);
        if (compact.find()) {
            return cleanNumberString(compact.group(1));
        }

        Matcher number = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(value);
        return number.find() ? cleanNumberString(number.group(1)) : "0";
    }

    //    收藏
    public String getFavoriteCount() {
        try {
            MobileElement ele = driver.findElement(
                    By.xpath("//*[contains(@content-desc,'收藏')]")
            );
            String desc = ele.getAttribute("content-desc");
            int at = desc.indexOf("收藏");
            if (at >= 0) {
                // "未选中，收藏1.2万，按钮" 这类文案要按万/亿换算，不能只截数字。
                return extractStatNumber(desc.substring(at + 2));
            }
        } catch (Exception ignored) {
        }

        // fallback：UI 上的数字 TextView
        try {
            MobileElement tv = driver.findElement(By.xpath("//*[@resource-id='com.ss.android.ugc.aweme:id/d8d']"));
            return cleanNumberString(tv.getText());
        } catch (Exception ignored) {
        }

        return "0";
    }

    //    分享
    public String getShareCount() {
        try {
            MobileElement ele = driver.findElement(
                    By.xpath("//*[contains(@content-desc,'分享')]")
            );
            String desc = ele.getAttribute("content-desc");
            int at = desc.indexOf("分享");
            if (at >= 0) {
                return extractStatNumber(desc.substring(at + 2));
            }
        } catch (Exception ignored) {
        }

        // fallback
        try {
            MobileElement tv = driver.findElement(
                    By.xpath("//*[@resource-id='com.ss.android.ugc.aweme:id/ybe']")
            );
            return cleanNumberString(tv.getText());
        } catch (Exception ignored) {
        }

        return "0";
    }


    // ---------------------------------------------------------
    // 评论区抓取
    // ---------------------------------------------------------
    private boolean openComments() {
        String[] xps = {
                "//*[@resource-id='com.ss.android.ugc.aweme:id/ap_']",
                "//*[contains(@resource-id,'comments')]"
        };
        for (String xp : xps) {
            Optional<MobileElement> opt = findFirst(xp);
            if (opt.isPresent()) {
                try {
                    opt.get().click();
                    Thread.sleep(600);
                    return true;
                } catch (Exception ignored) {
                }
            }
        }
        return false;
    }

    private void closeComments() {
        try {
            driver.navigate().back();
            Thread.sleep(400);
        } catch (Exception ignored) {
        }
    }

    private List<String> getAllComments() {
        List<String> out = new ArrayList<>();
        String xp = "//*[contains(@resource-id,'comment')]";

        for (int i = 0; i < 20; i++) {
            List<MobileElement> eles = findAll(xp);
            for (MobileElement e : eles) {
                String t = safeText(e);
                if (!t.isEmpty()) out.add(t);
            }
            if (!swipeUp()) break;
        }
        return out;
    }

    // ---------------------------------------------------------
    // ⭐ 视频时长解析（线程版）
    // 抖音只在按住进度条时显示"当前/总时长"气泡（如 00:06 / 00:20），松手后气泡消失，
    // 所以必须先按住进度条，保持触摸时再读层级，读完把进度拖回开头再松手。
    // ---------------------------------------------------------
    private int extractVideoDuration(String deviceId) {
        Process swipe = null;
        try {
            ensureCrawlActive();
            String visible = driver.getPageSource();
            // Photo carousels have no video duration; scrubbing here changes the selected photo.
            if (isPhotoPost(visible)) return 0;
            Integer readable = parseDurationFromXml(visible);
            if (readable != null) return readable;
            // 39.3.0：进度条不点一下视频不出现。先单击唤出控件、重读一次层级——
            // 能直接读到就不必去拖进度条。拖动/按住超过 500ms 会触发抖音的长按预览
            // 小窗（"上滑可精准调节进度"），那个小窗会被一起录进视频里。
            revealPlayerControls();
            Integer revealedRead = parseDurationFromXml(driver.getPageSource());
            if (revealedRead != null) return revealedRead;
            Integer scrubbed = scrubProgressBarDuration(deviceId);
            if (scrubbed != null && scrubbed > 0) return scrubbed;
            // 兜底：在真实进度条所在高度上拖动，而不是按屏幕高度比例估算的 y。
            adbTap(deviceId, 540, 1200);
            int screenH = driver.manage().window().getSize().height;
            String swipeY = String.valueOf(findProgressBarY(screenH));
            // Only this worker calls the driver. A timed-out helper thread must not keep using it.
            // 时长从 3000ms 压到 700ms：3 秒的按住相当于长按，抖音会弹出预览小窗并常驻。
            swipe = adbSwipe(deviceId, 300, Integer.parseInt(swipeY), 900, Integer.parseInt(swipeY), 700);
            for (int attempt = 0; attempt < 3; attempt++) {
                Thread.sleep(450);
                Integer duration = parseDurationFromXml(driver.getPageSource());
                if (duration != null && duration > 0) return duration;
            }
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("读取视频时长被中断", e);
        } catch (Exception e) {
            logger.log(java.util.logging.Level.WARNING, "读取视频时长失败", e);
            return 0;
        } finally {
            if (swipe != null) {
                try {
                    if (!swipe.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) swipe.destroyForcibly();
                } catch (InterruptedException e) {
                    swipe.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** 点一下视频中部唤出播放控件（进度条/时间气泡只在控件可见时存在于层级里）。 */
    private void revealPlayerControls() {
        try {
            if (findProgressBar() != null) return;
            int[] size = windowSize();
            tapCenterByCoordinate(size[0] / 2, size[1] / 2);
            Thread.sleep(700);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("唤出播放控件被中断", e);
        } catch (Exception e) {
            logger.fine("唤出播放控件失败: " + e.getMessage());
        }
    }

    private int findProgressBarY(int fallback) {
        MobileElement bar = findProgressBar();
        if (bar == null) return fallback;
        try {
            Rectangle rect = bar.getRect();
            return rect.y + rect.height / 2;
        } catch (Exception e) {
            return fallback;
        }
    }

    private int[] windowSize() {
        org.openqa.selenium.Dimension size = driver.manage().window().getSize();
        return new int[]{size.getWidth(), size.getHeight()};
    }

    /**
     * 按住进度条读出总时长，然后把进度拖回 00:00，保证后续录屏从头开始。
     *
     * <p>拖动改用 adb 的 {@code input swipe}：命令自己会在结束帧抬起手指，设备端不会
     * 残留"按住"状态。原实现把 pointerDown 与 pointerUp 拆成两次 perform，up 偶尔被
     * 丢掉，抖音就一直保留长按预览小窗（画中画 + "上滑可精准调节进度"），这个状态
     * 会被一起录进视频里。</p>
     *
     * <p>返回 null 表示这一版抖音没有可用的时间气泡。</p>
     */
    private Integer scrubProgressBarDuration(String deviceId) {
        MobileElement bar = findProgressBar();
        if (bar == null) {
            // 权限弹窗/引导页会盖住进度条，清掉后再找一次。
            SystemDialogGuard.dismiss(driver);
            bar = findProgressBar();
        }
        if (bar == null) return null;
        Rectangle rect;
        try {
            rect = bar.getRect();
        } catch (Exception e) {
            return null;
        }
        if (rect.width < 60 || rect.height <= 0) return null;
        int barY = rect.y + rect.height / 2;
        int pressX = rect.x + Math.max(8, rect.width / 10);
        // 抖音只显示"当前播放位置"，不显示总时长。把进度按到最右端时，当前位置就等于总时长，
        // 所以探测点必须落在进度条末端（旧实现只按到 10% 处，读到的永远是个位数秒）。
        int probeX = rect.x + rect.width - 4;
        try {
            Process drag = adbSwipe(deviceId, pressX, barY, probeX, barY, 700);
            Integer seconds = null;
            for (int attempt = 0; attempt < 4 && seconds == null; attempt++) {
                Thread.sleep(250);
                seconds = parseDurationFromXml(driver.getPageSource());
            }
            waitProcess(drag, 5);
            if (seconds != null && seconds > 0) {
                logger.info("按住进度条读到视频时长: " + seconds + " 秒");
            } else {
                logger.info("按住进度条未读到时间气泡，回退 adb 划动方式");
            }
            return seconds;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("读取视频时长被中断", e);
        } catch (Exception e) {
            logger.log(java.util.logging.Level.WARNING, "按住进度条读取时长失败", e);
            return null;
        } finally {
            // 无论读到与否都把进度拖回开头：录屏必须从头开始，这一步同时保证
            // 最后一次触摸是以抬起结束的。
            try {
                waitProcess(adbSwipe(deviceId, probeX, barY, rect.x + 2, barY, 300), 5);
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            logger.info("进度条已回到开头，可以开始录屏");
        }
    }

    /** 用 adb 注入一次拖动；返回的进程结束时系统会自动抬起手指（不会残留 down 状态）。 */
    private Process adbSwipe(String deviceId, int x1, int y1, int x2, int y2, int durationMs) {
        try {
            return AndroidCollector.current().adb("-s", deviceId, "shell", "input", "swipe",
                    String.valueOf(x1), String.valueOf(y1), String.valueOf(x2), String.valueOf(y2),
                    String.valueOf(durationMs))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (Exception e) {
            logger.fine("adb swipe 启动失败: " + e.getMessage());
            return null;
        }
    }

    private void waitProcess(Process process, int seconds) {
        if (process == null) return;
        try {
            if (!process.waitFor(seconds, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    /** 长按画面留下的预览浮层特征文本（画中画小窗旁边的提示语）。 */
    private static final String LONG_PRESS_OVERLAY_HINT = "精准调节进度";

    /**
     * 清掉长按预览浮层（画中画小窗 + "上滑可精准调节进度"）。
     *
     * <p>这个浮层是触摸 down 没有正常抬起时留下的：抖音认为手指还按着，就一直显示
     * 预览小窗。这里用 adb 注入一次完整 tap（自带 down+up）强制复位触摸状态，
     * 顺带把进度按到开头。</p>
     */
    private void resetLongPressOverlay(String deviceId) {
        try {
            String source = driver.getPageSource();
            if (source == null || !source.contains(LONG_PRESS_OVERLAY_HINT)) return;
            logger.warning("检测到长按预览浮层（会录进小窗），注入 tap 复位触摸状态");
            MobileElement bar = findProgressBar();
            int h = driver.manage().window().getSize().height;
            int x = bar == null ? 30 : Math.max(4, bar.getRect().x + 2);
            int y = bar == null ? (int) (h * 0.94) : bar.getRect().y + bar.getRect().height / 2;
            adbTap(deviceId, x, y);
            Thread.sleep(700);
            if (driver.getPageSource().contains(LONG_PRESS_OVERLAY_HINT)) {
                logger.warning("长按浮层仍在，再补一次 tap");
                adbTap(deviceId, x, y);
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.fine("复位长按浮层失败: " + e.getMessage());
        }
    }

    /** 详情页底部的进度条：优先按 content-desc，其次取屏幕下半部最宽的 SeekBar。 */
    private MobileElement findProgressBar() {
        try {
            List<MobileElement> byDesc = driver.findElements(By.xpath("//*[@content-desc='进度条']"));
            if (!byDesc.isEmpty()) return byDesc.get(0);
        } catch (Exception e) {
            logger.fine("按 content-desc 查找进度条失败: " + e.getMessage());
        }
        try {
            MobileElement widest = null;
            int widestWidth = 0;
            int screenHeight = driver.manage().window().getSize().height;
            for (MobileElement element : driver.findElements(By.className("android.widget.SeekBar"))) {
                Rectangle rect = element.getRect();
                if (rect.y < screenHeight / 2 || rect.width <= widestWidth) continue;
                widest = element;
                widestWidth = rect.width;
            }
            return widest;
        } catch (Exception e) {
            logger.fine("按 SeekBar 查找进度条失败: " + e.getMessage());
            return null;
        }
    }

    private void adbTap(String deviceId, int x, int y) throws Exception {
        Process process = AndroidCollector.current().adb("-s", deviceId, "shell", "input", "tap",
                String.valueOf(x), String.valueOf(y))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("ADB tap 超时");
            }
            if (process.exitValue() != 0) throw new IllegalStateException("ADB tap 失败");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static final Pattern DATE_STAMP =
            Pattern.compile("\\d{4}\\s*[-/年]\\s*\\d{1,2}\\s*[-/月]\\s*\\d{1,2}");
    private static final Pattern DURATION_WITH_HOURS =
            Pattern.compile("(?<![\\d:])(\\d{1,2}):([0-5]\\d):([0-5]\\d)(?![\\d:])");
    private static final Pattern DURATION_MINUTES =
            Pattern.compile("(?<![\\d:])(\\d{1,3}):([0-5]\\d)(?![\\d:])");

    /**
     * 从页面层级里解析播放时长（秒）。
     * 必须排除"发布时间：2026-11-23 13:59"这类文本，否则 13:59 会被当成 13 分 59 秒，
     * 进而把 20 秒的视频录成 10 分钟。
     */
    static Integer parseDurationFromXml(String xml) {
        if (xml == null) return null;
        Matcher attributes = Pattern.compile("(?:text|content-desc)=\"([^\"]*)\"").matcher(xml);
        int maximum = 0;
        while (attributes.find()) {
            String value = attributes.group(1);
            if (DATE_STAMP.matcher(value).find()) continue;
            if (value.contains("发布") || value.contains("属地")) continue;
            Matcher hours = DURATION_WITH_HOURS.matcher(value);
            while (hours.find()) {
                int seconds = Integer.parseInt(hours.group(1)) * 3600
                        + Integer.parseInt(hours.group(2)) * 60
                        + Integer.parseInt(hours.group(3));
                maximum = Math.max(maximum, seconds);
            }
            Matcher minutes = DURATION_MINUTES.matcher(value);
            while (minutes.find()) {
                int seconds = Integer.parseInt(minutes.group(1)) * 60 + Integer.parseInt(minutes.group(2));
                maximum = Math.max(maximum, seconds);
            }
        }
        return maximum > 0 ? maximum : null;
    }

    private Map<String, Object> videoSummary(Map<String, Object> video) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("uid", video.get("uid"));
        summary.put("video_index", video.get("video_index"));
        return summary;
    }

    private static void ensureCrawlActive() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("采集已取消");
    }

    private static boolean isPhotoPost(String source) {
        return source.contains("text=\"图文\"") || source.contains("content-desc=\"图文\"")
                || source.contains("text=\"动图\"");
    }

    private String recordVideoToFile(int index, int durationSec, String deviceId, String douyinId,
                                     String uid, String address, Map<String, Object> metadata) {
        // 录屏前先清掉系统权限弹窗，否则录到的是一张弹窗画面。
        SystemDialogGuard.dismiss(driver);
        // 触摸 down 没抬起时抖音会长按预览小窗常驻，必须先复位再录，否则整段视频都带小窗。
        resetLongPressOverlay(deviceId);
        boolean photo = !Boolean.TRUE.equals(metadata.get("duration_known")) && isPhotoPost(driver.getPageSource());
        metadata.put("recording_is_photo", photo);
        String previousPath;
        if (address == null) {
            Video previous = videoService.selectVideoByUId(uid);
            previousPath = previous == null ? null : previous.getVideoPath();
        } else {
            AddressVideo previous = addressVideoService.selectAddressVideo(uid, address);
            previousPath = previous == null ? null : previous.getVideoPath();
        }
        String reusable = reusableRecording(previousPath);
        if (reusable != null) {
            try {
                RecordingIntegrity.verify(Path.of(reusable), photo ? 0 : durationSec);
                logger.info("续采评论，复用已保存录屏: " + reusable);
                return reusable;
            } catch (IOException e) {
                logger.warning("既有录屏校验失败，尝试重新采集: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("校验已有录屏时已取消采集", e);
            }
        }

        int segmentLength = 30; // 每段30秒
        int totalSegments = (int) Math.ceil(durationSec / (double) segmentLength);

        String timestamp = String.valueOf(System.currentTimeMillis());

        // === 1️⃣ 构建 douyinId 目录 ===
        Path douyinDir = Paths.get(videoOutputFolder, douyinId);

        try {
            if (!Files.exists(douyinDir)) {
                Files.createDirectories(douyinDir);
                logger.info("创建视频目录: " + douyinDir);
            }

            // 最终合并文件
            String finalFilename = douyinDir.resolve(
                    String.format("video_%03d_%s.mp4", index + 1, timestamp)
            ).toString();

            List<String> segmentFiles = new ArrayList<>();

            AndroidDriver<?> androidDriver = (AndroidDriver<?>) driver;
            AdbVideoRecorder recorder = new AdbVideoRecorder(AndroidCollector.current().adbPrefix(), 15, 45);

            for (int part = 1; part <= totalSegments; part++) {

                int startTime = (part - 1) * segmentLength;
                int thisDuration = Math.min(segmentLength, durationSec - startTime);
                if (thisDuration <= 0) break;

                String partFile = douyinDir.resolve(
                        String.format("video_%03d_%s_part%02d.mp4",
                                index + 1, timestamp, part)
                ).toString();

                logger.info("开始录制分段 " + part + "/" + totalSegments +
                        " → " + thisDuration + " 秒 → " + partFile);

                ensureCrawlActive();
                // Also keep the Appium session alive during longer recordings over ADB.
                if (!"com.ss.android.ugc.aweme".equals(androidDriver.getCurrentPackage())) {
                    throw new IllegalStateException("录制时已离开抖音页面");
                }
                if (!photo) ensurePlayingBeforeRecording(deviceId);
                recorder.recordSegment(deviceId, thisDuration, Paths.get(partFile));
                try {
                    RecordingIntegrity.verify(Path.of(partFile), photo ? 0 : thisDuration);
                } catch (IOException integrity) {
                    // 偶发：设备编码器忙/页面刚切换时 screenrecord 会提前退出，pull 回几十 KB 的空文件。
                    // 重试一次通常就能拿到完整分段，不必因此中止整个账号。
                    logger.warning("录屏无效（" + integrity.getMessage() + "），恢复播放后重录: " + partFile);
                    ensureVideoDetailPage(deviceId);
                    if (!photo) ensurePlayingBeforeRecording(deviceId);
                    recorder.recordSegment(deviceId, thisDuration, Paths.get(partFile));
                    RecordingIntegrity.verify(Path.of(partFile), photo ? 0 : thisDuration);
                }

                // 录完再验一次有没有画面在动：抖音偶尔会在开录瞬间把视频停住，
                // 这时录到的是整段静止画面，恢复播放后重录一次即可拿到正常录屏。
                for (int retry = 1; !photo && retry <= 2 && RecordingMotion.isFrozen(Path.of(partFile), thisDuration); retry++) {
                    logger.warning("录屏画面静止（视频未播放），第 " + retry + " 次恢复播放后重录: " + partFile);
                    ensurePlayingBeforeRecording(deviceId);
                    recorder.recordSegment(deviceId, thisDuration, Paths.get(partFile));
                    RecordingIntegrity.verify(Path.of(partFile), photo ? 0 : thisDuration);
                }
                if (!photo && RecordingMotion.isFrozen(Path.of(partFile), thisDuration)) {
                    logger.warning("录屏仍为静止画面（源视频可能本身是静态镜头）: " + partFile);
                }

                segmentFiles.add(partFile);
            }

            // 只有一段，直接返回
            if (segmentFiles.size() == 1) {
                return segmentFiles.get(0);
            }

            // 多段合并
            VideoMergeTest.mergeVideoSegments(segmentFiles, finalFilename);

            return finalFilename;

        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("分段录制失败", e);
        }
    }

    private void resumePausedVideo() {
        driver.findElements(By.xpath("//*[@clickable='true' and (@content-desc='播放视频' "
                        + "or starts-with(@content-desc,'播放视频，') or starts-with(@content-desc,'播放视频,')"
                        + " or starts-with(@content-desc,'继续播放'))]"))
                .stream().filter(MobileElement::isDisplayed).findFirst().ifPresent(MobileElement::click);
    }

    /** 判断画面是否在动的采样间隔：视频播放时 450ms 内画面必然变化。 */
    private static final int MOTION_GAP_MILLIS = 450;
    /** 只比对视频画面区域，避开状态栏时钟（整分钟会跳字）。 */
    private static final double MOTION_TOP_RATIO = 0.10;
    private static final double MOTION_BOTTOM_RATIO = 0.66;

    /**
     * 录屏前确认视频真的在播放。
     *
     * <p>拖动进度条读完时长后抖音会停在暂停状态（进度条回到开头但不再自动播放），
     * 直接录屏会录到一整段静止画面。暂停态中央只有一层半透明 ▶ 覆盖层，它不在无障碍层级里，
     * 所以这里用"连续截图是否变化"来判定，发现静止就点视频区域续播，最多重试 4 次。</p>
     */
    private void ensurePlayingBeforeRecording(String deviceId) {
        // 系统权限弹窗盖住页面时截图也是静止的，先点掉，避免把弹窗当成"视频暂停"乱点。
        SystemDialogGuard.dismiss(driver);
        if (screenMoving(deviceId)) {
            logger.info("录屏前确认视频正在播放");
            return;
        }
        for (int attempt = 1; attempt <= 3; attempt++) {
            // 页面已经漂走时再点画面只会越点越远（实测点进过私信页），先回详情页。
            if (!onVideoDetailPage()) {
                logger.warning("录屏前页面已不在视频详情页，停止点击并返回详情页");
                ensureVideoDetailPage(deviceId);
                if (!onVideoDetailPage()) return;
            }
            logger.info("录屏前检测到画面静止（视频暂停），第 " + attempt + " 次尝试恢复播放");
            if (attempt % 2 == 1) {
                tapVideoArea(deviceId);
            } else {
                // 偶发：覆盖层挡住了点击，退回无障碍层里的"播放视频"按钮。
                try {
                    resumePausedVideo();
                } catch (Exception e) {
                    logger.fine("点击播放按钮失败: " + e.getMessage());
                }
            }
            pauseQuietly(900);
            if (screenMoving(deviceId)) {
                logger.info("视频已恢复播放，开始录屏");
                return;
            }
        }
        logger.warning("录屏前未确认视频续播，先录一段，静止则自动重录");
    }

    /** 点视频画面中间（正好是暂停态 ▶ 覆盖层的位置，避开右侧点赞列与底部作者信息）切回播放。 */
    private void tapVideoArea(String deviceId) {
        int[] size = windowSize();
        int x = size[0] / 2;
        int y = (int) (size[1] * 0.44);
        if (deviceId != null) {
            try {
                adbTap(deviceId, x, y);
                return;
            } catch (Exception e) {
                logger.fine("adb 点击视频区域失败，改用 Appium 点击: " + e.getMessage());
            }
        }
        try {
            tapCenterByCoordinate(x, y);
        } catch (Exception e) {
            logger.fine("Appium 点击视频区域失败: " + e.getMessage());
        }
    }

    /**
     * 确保当前停在视频详情页。
     *
     * <p>采集途中点过头像、私信或评论区后页面会漂移。实测出现过：滑到作者主页后点击落到"私信"，
     * 之后整个视频的时长读取、续播、录制全部作用在聊天页上——时长读不到（兜底 30 秒）、
     * 画面判定为"暂停"、最后录出 0 秒文件，整轮中止。因此每个视频开始前都要先校验并退回详情页。</p>
     */
    private void ensureVideoDetailPage(String deviceId) {
        for (int attempt = 0; attempt < 3; attempt++) {
            SystemDialogGuard.dismiss(driver);
            if (onVideoDetailPage()) return;
            logger.warning("当前页面不是视频详情页，返回上一层（第 " + (attempt + 1) + " 次）");
            try {
                driver.navigate().back();
            } catch (Exception e) {
                logger.fine("返回上一层失败: " + e.getMessage());
            }
            pauseQuietly(1500);
        }
        logger.warning("多次尝试仍未回到视频详情页，继续执行（可能出现录制异常）");
    }

    /** 视频详情页 = 有右侧评论入口/进度条，且不是私信聊天、作者主页、评论区面板。 */
    private boolean onVideoDetailPage() {
        try {
            String activity = ((AndroidDriver<?>) driver).currentActivity();
            if (activity != null) {
                String name = activity.toLowerCase();
                if (name.contains("chatroom") || name.contains("profile")) return false;
            }
            if (!driver.findElements(By.xpath("//*[contains(@text,'发消息') or contains(@text,'按住说话')"
                    + " or contains(@text,'删除会话') or contains(@text,'抖音号：')]")).isEmpty()) {
                return false;
            }
            if (!driver.findElements(By.xpath("//*[@resource-id='com.ss.android.ugc.aweme:id/e8h'"
                    + " and contains(@text,'评论')]")).isEmpty()) {
                return false;
            }
            return !driver.findElements(By.xpath(
                    "//*[starts-with(@content-desc,'评论') and not(contains(@content-desc,'放大'))]"
                            + " | //*[@content-desc='进度条']"
                            + " | //*[contains(@resource-id,'com.ss.android.ugc.aweme:id/desc')]")).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** 连续两张截图是否不同 = 视频是否在播放。截图失败时按"在播放"处理，避免误点导致暂停。 */
    private boolean screenMoving() {
        return screenMoving(null);
    }

    /**
     * 连续取两帧判断画面是否在动。
     *
     * <p>优先用 adb screencap：视频是 SurfaceView 渲染的，Appium 的 getScreenshotAs 在部分场景
     * 返回的是同一帧静态快照，两张"完全相同"会把正在播放的视频误判成暂停，进而反复点击画面
     * （实测把页面点进过作者主页/私信页，整段采集错位）。</p>
     */
    private boolean screenMoving(String deviceId) {
        try {
            BufferedImage first = screenFrame(deviceId);
            Thread.sleep(MOTION_GAP_MILLIS);
            BufferedImage second = screenFrame(deviceId);
            if (first == null || second == null) return true;
            boolean moving = RecordingMotion.framesDiffer(crop(first), crop(second));
            if (!moving) logger.fine("截图比对：画面静止");
            return moving;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("判断视频是否播放被中断", e);
        } catch (Exception e) {
            logger.fine("截图比对失败: " + e.getMessage());
            return true;
        }
    }

    private BufferedImage screenFrame(String deviceId) {
        if (deviceId != null) {
            BufferedImage viaAdb = adbScreencap(deviceId);
            if (viaAdb != null) return viaAdb;
        }
        try {
            byte[] raw = driver.getScreenshotAs(org.openqa.selenium.OutputType.BYTES);
            return ImageIO.read(new ByteArrayInputStream(raw));
        } catch (Exception e) {
            logger.fine("截图失败: " + e.getMessage());
            return null;
        }
    }

    /** adb exec-out screencap -p：能抓到 SurfaceView 里的真实视频画面。 */
    private BufferedImage adbScreencap(String deviceId) {
        try {
            Process process = AndroidCollector.current()
                    .adb("-s", deviceId, "exec-out", "screencap", "-p").start();
            byte[] raw;
            try (java.io.InputStream in = process.getInputStream()) {
                raw = in.readAllBytes();
            }
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0 || raw.length < 1024) return null;
            return ImageIO.read(new ByteArrayInputStream(raw));
        } catch (Exception e) {
            logger.fine("adb 截图失败: " + e.getMessage());
            return null;
        }
    }

    /** 截掉状态栏与底部静态区，只留视频画面。 */
    private static BufferedImage crop(BufferedImage image) {
        int top = (int) (image.getHeight() * MOTION_TOP_RATIO);
        int bottom = Math.min(image.getHeight(), (int) (image.getHeight() * MOTION_BOTTOM_RATIO));
        if (bottom - top < 40) return image;
        return image.getSubimage(0, top, image.getWidth(), bottom - top);
    }

    private void pauseQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------
    // 截图保存
    // ---------------------------------------------------------
    private String saveScreenshot(int index) {
        try {
            String timestamp = String.valueOf(System.currentTimeMillis());
            String filename = String.format("%s\\screenshot_%03d_%s.png",
                    screenshotFolder, index + 1, timestamp);

            File src = driver.getScreenshotAs(org.openqa.selenium.OutputType.FILE);
            File dest = new File(filename);

            if (!dest.getParentFile().exists()) dest.getParentFile().mkdirs();
            Files.move(src.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            return filename;

        } catch (Exception e) {
            logger.warning("截图保存失败: " + e.getMessage());
            return "";
        }
    }


    public static final String[] WORKS_COUNT_XPATHS = {
            "//*[contains(@text, '作品')]",
            "//*[contains(@content-desc, '作品')]",
            // 720x1600 主页：作品Tab 容器内 "作品"文本 与 数量（如 1251）为兄弟节点，
            // 数量在 FrameLayout 子级 TextView，label 自身 parse 不出数字时用它兜底。
            "//*[@text='作品' or @content-desc='作品']/parent::*/android.widget.FrameLayout//android.widget.TextView",
            "//*[contains(@text, '作品') and not(contains(@resource-id, 'tab'))]/preceding-sibling::android.widget.TextView[1]",
            "//*[contains(@text, '作品') and not(contains(@resource-id, 'tab'))]/following-sibling::android.widget.TextView[1]",
            "//*[contains(@resource-id, 'works') and not(contains(@resource-id, 'tab'))]",
            "//*[contains(@resource-id, 'video') and not(contains(@resource-id, 'tab'))]",
            "//*[@resource-id='com.ss.android.ugc.aweme:id/f73']",
            "//*[contains(@resource-id, 'tab_title') and contains(@text, '作品')]/../preceding-sibling::*[1]",
            "//*[@text='作品']/../android.widget.TextView[1]",
            "//*[contains(@text, '作品')]/..//android.widget.TextView[1]",
            "//*[contains(@text, '作品')]/ancestor::*[1]/android.widget.TextView[1]"
    };


    // ---------------------------------------------------------
    // ⭐ 主流程：录制所有视频 + 获取评论 + 截图 + 保存数据
    // ---------------------------------------------------------
    public List<Map<String, Object>> recordAllVideosAndComments(String deviceId, String accountName, String tags) {

        logger.info("开始录制所有视频并获取评论");

        List<Map<String, Object>> allVideoData = new ArrayList<>();
        Set<String> processed = new HashSet<>();

        int index = 0;
        int maxVideos = 0;

        // 抖音的营销浮层（优惠券/商城）会整屏盖住主页，先关掉再判断页面，
        // 否则作品网格一张都读不到，会被误判成"页面结构变了"。
        DouyinOverlayGuard.dismiss(driver);

        // 必须进入主页 & 作品区
        if (!isOnProfilePage()) {
            DouyinAppCrashedException.check(driver, "进入个人主页");
            logger.warning("不在个人主页");
            throw new IllegalStateException("未能进入预期采集页面（不在个人主页），停止本轮等待重试");
        }


        for (String xpath : WORKS_COUNT_XPATHS) {
            try {
                MobileElement el = (MobileElement) driver.findElement(By.xpath(xpath));
                String text = el.getText().trim();

                if (!text.isEmpty()) {
                    try {
                        // 去掉非数字字符，只取数字
                        int parsedCount = VideoCommentsFetcher.parseDouyinCount(text);
                        if (parsedCount >= 0) {
                            maxVideos = parsedCount;
                            logger.info("解析到作品数量: " + maxVideos);
                            break; // 找到第一个有效的就用
                        }
                    } catch (NumberFormatException ignored) {
                        logger.warning("无法解析作品数量");
                    }
                }
            } catch (Exception e) {
                // 找不到元素就跳到下一个 xpath
            }
        }

        if (maxVideos <= 0) {
            // 整号模式下不能再退回 100：主页作品数解析失败时，100 会把几百条作品的号截断。
            maxVideos = FULL_ACCOUNT_PASS ? FULL_ACCOUNT_MAX_VIDEOS : 100;
            logger.warning("无法解析作品数量，使用默认 " + maxVideos);
        }

        // "前六条"按账号累计封顶。跨轮次采集时，每轮都从主页第一格点进去，
        // 命中哪条取决于当时的置顶/排序，只按本轮循环次数限制会让同一账号越采越多。
        // 业务口径：地址获取任务走 addressVideosAndComments，不受这里影响；
        // 人员获取任务只要标签带"前六条"，就封顶 6 条视频及其评论等数据。
        boolean firstSix = tags.contains("前六条")
                || (FIRST_SIX_DEFAULT_ON && !tags.contains("全部") && !tags.contains("不限"));
        long alreadySaved = countSavedVideos(accountName);
        // 标签与实际模式一起打出来：实测有账号明明是"前六条"任务却一路采集到 18、25 条，
        // 事后翻日志看不出到底是标签没带上还是统计条数失真，调这一行就能定责。
        logger.info("采集模式判定: 标签=[" + tags + "] 前六条封顶=" + firstSix
                + " 已入库=" + alreadySaved + " 条");
        // 名额满后不再新增作品，但允许回到已入库的那几条上把没采完的评论补齐。
        // 这里如果直接 return，任务会永远停在"已保存 6 / 已核验 1"，每轮白烧一次重试直到失败。
        boolean repairOnly = firstSix && alreadySaved >= FIRST_SIX_LIMIT;
        if (repairOnly) {
            // 已存 6 条（或更多）且这 6 条的数据都齐了，就没有任何要采的东西了：
            // 直接结束本轮，连主页都不用点进去、视频也不用点开——服务层看到空结果会按
            // 「已保存 >= 页面目标 且 已核验 >= 页面目标」把任务置为已完成。
            long completeNow = countCompleteSavedVideos(accountName, tags);
            if (completeNow >= FIRST_SIX_LIMIT) {
                logger.info("「前六条」已入库 " + alreadySaved + " 条，其中数据完整 " + completeNow
                        + " 条，无需再进主页采集，本轮直接结束");
                return new ArrayList<>();
            }
            logger.info("「前六条」已入库 " + alreadySaved + " 条，数据完整的只有 " + completeNow
                    + " 条，本轮只补采未完成的那几条，不再新增作品");
        }
        if (firstSix) {
            if (repairOnly) {
                maxVideos = FIRST_SIX_LIMIT * 4;
            } else {
                maxVideos = (int) Math.min(maxVideos, FIRST_SIX_LIMIT - alreadySaved);
                logger.info("「前六条」已入库 " + alreadySaved + " 条，本轮最多再采 " + maxVideos + " 条");
            }
        }

        logger.info("总共需要处理的视频数量: " + maxVideos);

        if (!clickFirstVideo()) {
            DouyinAppCrashedException.check(driver, "点击主页首个作品");
            logger.warning("无法进入作品区");
            throw new IllegalStateException("未能进入作品区（作品卡片未渲染或被营销浮层遮挡），停止本轮等待重试");
        }

        long roundStart = System.currentTimeMillis();
        // 「前六条」必须一轮采完：业务口径是"点进这个人，把前 6 条（不足 6 条就全部）采完再退出"。
        // 原来按 10 分钟让出设备，实测 dyee1odajsyy 采到第 2 条就被让出、任务回到待执行，
        // 下一轮又从头搜索这个人 → 反复消耗搜索配额，还让用户看起来"第 2 条之后没继续下滑"。
        // 所以前六条模式下默认不限时（DOUYIN_FIRST_SIX_MINUTES=0），一条视频评论采到底、
        // 6 条全部采完才收工；需要防止设备被占太久时再设成正数分钟。
        // 前六条模式下默认不限时（FIRST_SIX_MINUTES=0），只有配了正数才做兜底。
        long roundLimitMinutes = firstSix ? FIRST_SIX_MINUTES : BATCH_MAX_MINUTES;
        long roundDeadline = roundLimitMinutes > 0
                ? roundStart + java.util.concurrent.TimeUnit.MINUTES.toMillis(roundLimitMinutes)
                : Long.MAX_VALUE;
        // "前六条"的循环上限要放宽：中间会跳过大量已入库作品，按 maxVideos 卡死会提前退出。
        int iterationBudget = firstSix ? Math.min(48, Math.max(maxVideos * 2, 24)) : maxVideos;
        // 作品序号从账号已入库条数往后接（见下方 video_index 计算），避免同一账号每次都写 video_index=1。
        // 防护：连续取不到 UID 判定落地页异常，中止本轮（见下方 UID 判断）。
        int emptyUidStreak = 0;
        // 本轮真正新增（而不是补采已有作品）的条数：「前六条」的名额要按它算，
        // 否则补采一条老作品就会占掉一个新名额，最后只入库 5 条却以为采满 6 条。
        int newSavedThisRound = 0;
        // 本轮采到的第一条作品 uid：主页滑到底会回绕，用它判断"已经走完一遍"。
        String firstUidThisRound = null;
        // 补采模式下连续跳过的新作品数：连够「前六条」的条数说明已越过全部已入库内容。
        int newSkippedInRepair = 0;

        while (index < iterationBudget) {
            if (firstSix && !repairOnly && newSavedThisRound >= maxVideos) {
                logger.info("「前六条」本轮已新增 " + newSavedThisRound + " 条，达到目标");
                break;
            }
            try {
                ensureCrawlActive();
                AnrGuard.recover(driver);
                // 上个视频处理完可能停在主页/私信/合集页，先退回视频详情页再读时长和录制。
                ensureVideoDetailPage(deviceId);
                // 确保最新 PageSource
                driver.getPageSource();
                logger.info("处理第 " + (index + 1) + " 个视频");

                MobileElement descEl = null;
                try {

                    descEl = driver.findElement(
                            By.id("com.ss.android.ugc.aweme:id/desc")
                    );
                } catch (Exception ignored) {
                }

                // ---------- desc（主来源 + 兜底） ----------
                String desc = normalize(safeText(descEl));
                if (desc.contains("广告")) {
                    logger.info("取到视频为 广告 ，跳过");
                    index++;
                    if (!swipeToNextVideo()) break;
                    continue;
                }


                Map<String, Object> uidMap = getVideoUniqueId();
                String uid = (String) uidMap.get("uid");
                String author = (String) uidMap.get("author");
                String rawTime = (String) uidMap.get("rawTime");
                String descCon = (String) uidMap.get("desc");

// UID 为空，直接跳过（非常重要）
                if (uid == null || uid.isEmpty()) {
                    emptyUidStreak++;
                    if (emptyUidStreak == 1) saveUidEmptyDiag(deviceId);
                    if (emptyUidStreak >= 8) {
                        logger.warning("连续 " + emptyUidStreak + " 次未获取到视频 UID，判定落地页非视频页（团购/搜索页？），中止本轮等待重试");
                        throw new IllegalStateException("落地页非视频页，连续取不到 UID，停止本轮等待重试");
                    }
                    logger.info("未获取到视频 UID，跳过（连续 " + emptyUidStreak + " 次）");
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
                emptyUidStreak = 0;
// 内存去重
                if (processed.contains(uid)) {
                    // 主页作品流滑到底后，抖音会回绕到第一条作品继续播。看到"本轮第一条"的 uid
                    // 再次出现就说明这个人的作品已经全部走完（比如只有 2 条作品却下了 6 条的任务），
                    // 继续滑只会在同样的几条里空转，直到把预算耗光，所以直接收工。
                    if (firstUidThisRound != null && firstUidThisRound.equals(uid) && newSavedThisRound > 0) {
                        logger.info("已滑回本轮第一条作品（该主页本轮共采 " + newSavedThisRound
                                + " 条），作品已到底，结束本轮");
                        break;
                    }
                    logger.info("视频已在本轮处理过，跳过");
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
// 数据库去重
                Video existing = videoService.selectVideoByUId(uid);
                if (hasRequiredVideoData(existing, tags)) {
                    logger.info("视频已存在数据库，跳过");
                    processed.add(uid); // 可选：避免后面再次查询 DB
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
                // 「前六条」名额已满：只补采已入库作品的评论，遇到新作品直接跳过，
                // 避免"已经采满 6 条还继续往里塞"。
                if (repairOnly && existing == null) {
                    logger.info("「前六条」名额已满，跳过新作品 uid=" + uid);
                    processed.add(uid);
                    // 「前六条」就是主页最前面的 6 个作品，全是新作品说明已经滑过全部
                    // 已入库内容了。继续往下翻只会一个个点开新作品再跳过（每个约 10 秒，
                    // 预算 48 个要白跑 8 分钟），这里直接收工。
                    if (++newSkippedInRepair >= FIRST_SIX_LIMIT) {
                        logger.info("「前六条」连续跳过 " + newSkippedInRepair + " 个新作品，已越过全部已入库内容，结束本轮");
                        break;
                    }
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
                newSkippedInRepair = 0;

                // ◆「前六条」写库前的硬闸门
                // 上面那个 break 只在本轮计数到顶时才生效，属于"软限制"：
                //   · 统计口径失真（账号名与库里 douyin_id 不一致）时 alreadySaved 偏小；
                //   · 同一账号被两个设备/两条任务并行采集时，各自算出的名额都是 6；
                //   · 标签里漏了"前六条"，firstSix 直接为 false，maxVideos 退化成作品总数。
                // 实测后果：at13720818677 攒到 18 条、laole50662 攒到 25 条。
                // 所以在真正写库之前，再用「库内实时条数」兜一次，超了就只跳过、不落库。
                if (firstSix && existing == null) {
                    long savedNow = countSavedVideos(accountName);
                    if (savedNow >= FIRST_SIX_LIMIT) {
                        logger.info("「前六条」写库前复核：库内已有 " + savedNow + " 条，跳过新作品 uid=" + uid);
                        processed.add(uid);
                        if (++newSkippedInRepair >= FIRST_SIX_LIMIT) {
                            logger.info("「前六条」连续跳过 " + newSkippedInRepair + " 个新作品，结束本轮");
                            break;
                        }
                        if (!swipeToNextVideo()) break;
                        index++;
                        continue;
                    }
                }
// Persist successfully before marking a video as processed.

// ↓↓↓ 这里才是真正的“新视频处理逻辑” ↓↓↓


//                ===========================================

                // ◆ 保存视频信息
                Map<String, Object> video = new LinkedHashMap<>();
                // 已入库的作品保留原有序号（补采评论时不能把它改成 7、8，否则"前六条"核验会漏掉它）
                // 已入库的作品保留原有序号（补采评论时不能把它改成 7、8，否则"前六条"核验会漏掉它）；
                // 新增作品按「库内已有 + 本轮已新增」续号。不能用 allVideoData.size()：
                // 它把 existing != null 的补采条目也算进去了，会出现 1,2,3,7,8 这种跳号。
                video.put("video_index", existing != null && existing.getVideoIndex() != null
                        ? existing.getVideoIndex()
                        : alreadySaved + newSavedThisRound + 1);
                video.put("uid", uid);
                video.put("comments_requested", tags != null && tags.contains("评论"));
                video.put("author", author);
                video.put("rawTime", rawTime);
                video.put("descCon", descCon);

                video.put("timestamp", LocalDateTime.now().toString());
                video.put("description", getVideoDescription());
                video.put("likes_count", getVideoStat("赞"));
                video.put("comments_count", getVideoStat("评论"));
                video.put("share_count", getShareCount());
                video.put("collect_count", getFavoriteCount());


                if (tags.contains("视频")) {
                    //                 ◆ 线程版解析视频时长（增加重试，确保获取到）
                    int duration = 0;
                    int maxRetry = 5;
                    for (int attempt = 1; attempt <= maxRetry; attempt++) {
                        duration = extractVideoDuration(deviceId);
                        Thread.sleep(1000);
                        if (duration > 0) break;
                        logger.info("⚠️ 视频时长获取失败，重试 " + attempt + "/" + maxRetry);
                        Thread.sleep(500); // 等待0.5秒再试
                    }
                    video.put("duration_known", duration > 0);
                    if (duration <= 0) duration = 30; // 解析失败时按 30 秒兜底
                    if (duration > MAX_RECORD_SECONDS) {
                        logger.warning("视频时长 " + duration + " 秒超过单次录制上限，按 "
                                + MAX_RECORD_SECONDS + " 秒录制");
                        duration = MAX_RECORD_SECONDS;
                    }
                    video.put("recording_duration_seconds", duration);
                    logger.info("本次录屏时长: " + duration + " 秒，页面时长已识别=" + video.get("duration_known"));

//                // ◆ 录制视频
                    String videoPath = recordVideoToFile(index, duration, deviceId, accountName, uid, null, video);
                    video.put("video_path", videoPath);
                } else {
                    video.put("video_path", "");
                }

                // ◆ 截图
                String screenshotPath = saveScreenshot(index);
                video.put("screenshot_path", screenshotPath);

                if (tags.contains("评论")) {

                    if (!"0".equals(video.get("comments_count"))) {
                        // 指定保存评论的目录
                        String videosDir = DouyinPathUtils.resolve("videosDir");

                        // 初始化抓取器
                        VideoCommentsFetcher fetcher = new VideoCommentsFetcher(driver, douyinTaskService,
                                accountContentService,
                                addressAccountContentService,
                                accountService);
// 抓取当前视频的全部评论（包含 totalComments + comments + json_path）
                        Map<String, Object> commentResult = fetcher.fetchAllComments("1", accountName, uid, deviceId, index, videosDir, (String) video.get("comments_count"));
// 取出评论数组
                        List<Map<String, Object>> comments = (List<Map<String, Object>>) commentResult.get("comments");
// 写入视频数据
                        video.put("comments", comments);
                        video.put("json_path", commentResult.get("json_path"));       // ✔ 正确：保存路径字符串
                        video.put("comments_complete", Boolean.TRUE.equals(commentResult.get("complete")));
                        video.put("comments_deferred", Boolean.TRUE.equals(commentResult.get("deferred")));
                        video.put("totalComments", commentResult.get("totalComments")); // ✔ 正确：真实总评论数

                        Thread.sleep(1000); // 等待0.5秒确保下一个视频加载完成
                    }

                } else {
                    List<Map<String, Object>> comments = new ArrayList<>();
                    video.put("comments", comments);
                    video.put("json_path", "");       // ✔ 正确：保存路径字符串
                    video.put("totalComments", ""); // ✔ 正确：真实总评论数

                }
                ensureCrawlActive();
                saveSingleVideo(video, deviceId, accountName);
                checkSavedComments(video);
                processed.add(uid);
                allVideoData.add(videoSummary(video));
                if (existing == null) newSavedThisRound++;
                if (existing == null && firstUidThisRound == null) firstUidThisRound = uid;


                logger.info("第 " + (index + 1) + " 个视频" + (Boolean.TRUE.equals(video.get("comments_deferred")) ? "已保存部分评论，稍后续采" : "处理完成"));

                // 何时结束本轮：
                //   ① 本轮条数到顶；② 本轮时长到顶；③ 排队的地址/发布者任务已经等太久。
                // 注意：单条视频的评论没采完（deferred）不再结束整轮——断点已经落盘，
                // 下一轮会回来续采。原先是 deferred 就直接 return，表现成"采一条视频就结束"。
                // 「前六条」例外：一轮必须把 6 条（不足 6 条就全部）采完，否则任务回到待执行、
                // 下一轮重新搜索这个人，白烧搜索配额，用户看到的就是"第 2 条之后就不下滑了"。
                // 整号模式（FULL_ACCOUNT_PASS，默认开）同理且更彻底：这个人的作品必须一轮采完，
                // 任何"本轮已采 N 条就让出"都会让任务回待执行、下一轮从主页第一格重来，
                // 用户看到的就是"永远只采前几条"。所以整号模式下这三个退出条件全部关掉。
                index++;
                boolean batchFull = !firstSix && !FULL_ACCOUNT_PASS && allVideoData.size() >= BATCH_MAX_VIDEOS;
                boolean roundTimeout = !FULL_ACCOUNT_PASS && System.currentTimeMillis() >= roundDeadline;
                boolean yieldToQueue = !firstSix && !FULL_ACCOUNT_PASS
                        && shouldYieldToQueue(deviceId, allVideoData.size(), roundStart);
                if (batchFull || roundTimeout || yieldToQueue) {
                    if (yieldToQueue) {
                        logger.info("本轮已处理 " + allVideoData.size() + " 条视频，让出设备处理排队任务，稍后继续");
                    } else if (roundTimeout) {
                        logger.info("本轮已达时间上限 " + roundLimitMinutes + " 分钟，已处理 "
                                + allVideoData.size() + " 条视频，让出设备稍后继续");
                    } else {
                        logger.info("本轮已处理 " + allVideoData.size() + " 条视频，达到单轮上限，稍后继续");
                    }
                    return new CrawlBatch(allVideoData);
                }

                // ◆ 滑到下一个视频，确保 UI 渲染完成
                if (!swipeToNextVideo()) break;
                Thread.sleep(500); // 等待0.5秒确保下一个视频加载完成

            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                if (e instanceof DouyinNotReadyException) {
                    // 无障碍连续读不到界面 = 抖音主线程卡死：必须让服务层 force-stop + 重启，
                    // 包装成"未保存完成"只会等 5 分钟继续在同一个卡死进程上重试。
                    throw (DouyinNotReadyException) e;
                }
                logger.log(java.util.logging.Level.SEVERE, "处理视频失败 index=" + index + " device=" + deviceId, e);
                throw new IllegalStateException("视频未保存完成，停止本轮等待重试", e);
            }
        }

        // Driver lifecycle is owned by DouyinVideoService; do not restart shared Appium.

        logger.info("总共处理视频数量: " + allVideoData.size());
        return allVideoData;
    }


    /**
     * 该账号已入库的作品条数（按 uid 去重），用于"前六条"的跨轮次累计封顶。
     *
     * <p>封顶宁可多算不可少算，所以优先用严格计数（按行数、忽略空白）；
     * 严格计数拿不到时再退回原来的去重计数，最后才按 0 处理。</p>
     */
    private long countSavedVideos(String accountName) {
        try {
            return videoService.countVideosStrict(accountName);
        } catch (RuntimeException e) {
            logger.warning("严格统计已入库条数失败，退回去重统计: " + e.getMessage());
        }
        try {
            return videoService.countVideos(accountName);
        } catch (RuntimeException e) {
            logger.warning("查询已入库作品数失败，按 0 处理: " + e.getMessage());
            return 0;
        }
    }

    /**
     * 该账号「前六条」范围内数据已经齐全的作品条数。
     *
     * <p>用来区分「已存 6 条但评论/录屏没采全」和「6 条都齐了」两种情况：
     * 前者需要回到主页补采，后者直接结束、连主页都不点进去。
     * 只统计 video_index 1~6，因为「前六条」的核验口径也是这 6 条
     * （见 {@code DouyinVideoService.countCompleteAccountVideos}）。</p>
     */
    private long countCompleteSavedVideos(String accountName, String tags) {
        try {
            Video query = new Video();
            query.setDouyinId(accountName);
            return videoService.selectVideoList(query).stream()
                    .filter(video -> StringUtils.isNotBlank(video.getUid()))
                    .filter(video -> video.getVideoIndex() != null
                            && video.getVideoIndex() >= 1 && video.getVideoIndex() <= FIRST_SIX_LIMIT)
                    .filter(video -> hasRequiredVideoData(video, tags))
                    .map(Video::getUid)
                    .distinct()
                    .count();
        } catch (RuntimeException e) {
            logger.warning("统计「前六条」已完整条数失败，按 0 处理: " + e.getMessage());
            return 0;
        }
    }

    /**
     * 是否该把设备让给排队的地址/发布者任务。
     *
     * <p>原先只要队列里有任务，处理完一条视频就让出，整体变成"一轮一条"。
     * 现在要求本轮至少采了 3 条、或本轮已经跑了 10 分钟才让出。</p>
     */
    private boolean shouldYieldToQueue(String deviceId, int savedThisRound, long roundStart) {
        if (!douyinTaskService.hasWaitingTasks(deviceId)) return false;
        return savedThisRound >= 3
                || System.currentTimeMillis() - roundStart >= java.util.concurrent.TimeUnit.MINUTES.toMillis(10);
    }

    public void saveSingleVideo(Map<String, Object> map, String devId, String douyinId) {

        Video video = new Video();

        video.setVideoIndex(map.get("video_index") == null ? null :
                Long.valueOf(map.get("video_index").toString()));

//      录入视频uid
        video.setUid(map.get("uid") == null ? null :
                map.get("uid").toString());

        video.setDevId(devId);
        video.setDouyinId(douyinId);
        video.setCreateTime(new Date());

        // ==========================
        // comments → JSON 字符串存储
        // ==========================
        List<Map<String, Object>> comments = (List<Map<String, Object>>) map.get("comments");

        String commentsJson = (comments != null)
                ? JSONObject.toJSONString(comments)
                : "[]";

        video.setContent(commentsJson);


        // ==========================
        // 其他字段保持不变
        // ==========================
        video.setVideoPath(toWebPath((String) map.get("video_path")));
        video.setImagePath(toWebPath((String) map.get("screenshot_path")));

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("uid", map.get("uid"));
        if (Boolean.TRUE.equals(map.get("comments_requested"))) {
            json.put("comments_complete", Boolean.TRUE.equals(map.get("comments_complete"))
                    || "0".equals(String.valueOf(map.get("comments_count"))));
        }
        json.put("captured_at", map.get("timestamp"));
        json.put("duration_known", map.get("duration_known"));
        json.put("recording_duration_seconds", map.get("recording_duration_seconds"));
        json.put("recording_is_photo", map.get("recording_is_photo"));
        json.put("likes", map.get("likes_count"));
        json.put("comments", map.get("comments_count"));
        json.put("shares", map.get("share_count"));
        json.put("collects", map.get("collect_count"));
        json.put("author", map.get("author"));
        json.put("rawTime", map.get("rawTime"));
        json.put("descCon", map.get("descCon"));


        video.setJsonPath(toWebPath((String) map.get("json_path")));
        video.setJsonString(JSONObject.toJSONString(json));

        Video previous = videoService.selectVideoByUId(video.getUid());
        if (previous == null) {
            requireVideoWrite(videoService.insertVideo(video), video.getUid());
        } else {
            video.setId(previous.getId());
            if (!Boolean.TRUE.equals(map.get("comments_requested"))) {
                video.setContent(null);
            }
            mergeVideoMetadata(json, previous.getJsonString(), map);
            if (Boolean.TRUE.equals(map.get("comments_requested"))) {
                video.setContent(mergeCommentSnapshots(previous.getContent(), comments));
            }
            video.setJsonString(JSON.toJSONString(json));
            requireVideoWrite(videoService.updateVideo(video), video.getUid());
        }
    }


    public void saveSingleVideoByAddress(Map<String, Object> map, String devId, String douyinId, String address) {

        AddressVideo video = new AddressVideo();

        video.setVideoIndex(map.get("video_index") == null ? null :
                Long.valueOf(map.get("video_index").toString()));

        video.setUid(map.get("uid") == null ? null : map.get("uid").toString());
        video.setDevId(devId);
        video.setAddress(address);
        video.setDouyinId(douyinId);
        video.setCreateTime(new Date());

        // 评论 JSON
        List<Map<String, Object>> comments = (List<Map<String, Object>>) map.get("comments");
        video.setContent(comments != null ? JSONObject.toJSONString(comments) : "[]");

        video.setVideoPath(toWebPath((String) map.get("video_path")));
        video.setImagePath(toWebPath((String) map.get("screenshot_path")));
        video.setJsonPath(toWebPath((String) map.get("json_path")));

        // 视频基础 JSON
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("uid", map.get("uid"));
        if (Boolean.TRUE.equals(map.get("comments_requested"))) {
            json.put("comments_complete", Boolean.TRUE.equals(map.get("comments_complete"))
                    || "0".equals(String.valueOf(map.get("comments_count"))));
        }
        json.put("captured_at", map.get("timestamp"));
        json.put("duration_known", map.get("duration_known"));
        json.put("recording_duration_seconds", map.get("recording_duration_seconds"));
        json.put("recording_is_photo", map.get("recording_is_photo"));
        json.put("likes", map.get("likes_count"));
        json.put("comments", map.get("comments_count"));
        json.put("shares", map.get("share_count"));
        json.put("collects", map.get("collect_count"));
        json.put("author", map.get("author"));
        json.put("rawTime", map.get("rawTime"));
        json.put("descCon", map.get("descCon"));
        video.setJsonString(JSONObject.toJSONString(json));

        // =========================
        // 补账号粉丝数据（安全写法）
        // =========================
        try {
            Account account = accountService.selectByDouyinId(douyinId);
            if (account != null && account.getJsonString() != null) {

                Map<String, Object> accMap = JSON.parseObject(account.getJsonString());

                long followCount = parseLong(accMap.get("follow_count"));
                long fansCount = parseLong(accMap.get("fans_count"));
                long likesCount = parseLong(map.get("likes_count")); // 视频点赞数在原 map

                video.setFollowCount(followCount);
                video.setFansCount(fansCount);
                video.setLikesCount(likesCount);
            } else {
                video.setFollowCount(0l);
                video.setFansCount(0l);
                video.setLikesCount(0l);
            }
        } catch (Exception ignored) {
        }

        AddressVideo previous = addressVideoService.selectAddressVideo(video.getUid(), address);
        if (previous == null) {
            requireVideoWrite(addressVideoService.insertAddressVideo(video), video.getUid());
        } else {
            if (!Boolean.TRUE.equals(map.get("comments_requested"))) {
                video.setContent(null);
            }
            mergeVideoMetadata(json, previous.getJsonString(), map);
            if (Boolean.TRUE.equals(map.get("comments_requested"))) {
                video.setContent(mergeCommentSnapshots(previous.getContent(), comments));
            }
            video.setJsonString(JSONObject.toJSONString(json));
            requireVideoWrite(addressVideoService.updateCrawledAddressVideo(video), video.getUid());
        }
    }

    private static void requireVideoWrite(int affected, String uid) {
        if (affected != 1) throw new IllegalStateException("视频未成功写入数据库 uid=" + uid);
    }

    /**
     * 视频已入库、评论还没采完时的处理。
     *
     * <p>原实现直接抛异常中止整个账号本轮，结果是同一个视频被反复重跑、永远推进不到下一个
     * （现场：某视频角标 37 条、实际可见 26 条，滚到"没有更多了"仍被判未采完）。
     * 评论断点文件一直在写，下轮会接着续采，所以这里只告警、继续往下处理。</p>
     */
    private void checkSavedComments(Map<String, Object> video) {
        if (Boolean.TRUE.equals(video.get("comments_requested"))
                && !"0".equals(video.get("comments_count"))
                && !Boolean.TRUE.equals(video.get("comments_complete"))
                && !Boolean.TRUE.equals(video.get("comments_deferred"))) {
            Object collected = video.get("comments");
            int size = collected instanceof List<?> list ? list.size() : 0;
            logger.warning("视频已入库但评论未采完，保留断点下轮续采 uid=" + video.get("uid")
                    + " collected=" + size + " expected=" + video.get("totalComments"));
        }
    }

    private static String mergeCommentSnapshots(String previous, List<Map<String, Object>> collected) {
        if (collected == null || collected.isEmpty()) return null;
        Set<Object> combined = new LinkedHashSet<>();
        if (previous != null && !previous.isBlank()) combined.addAll(JSON.parseArray(previous));
        combined.addAll(collected);
        return JSON.toJSONString(combined);
    }

    private static void mergeVideoMetadata(Map<String, Object> metadata, String previous,
                                           Map<String, Object> collected) {
        if (previous == null || previous.isBlank()) return;
        JSONObject saved = JSON.parseObject(previous);
        if (saved == null) return;
        saved.forEach((key, value) -> metadata.putIfAbsent(key, value));
        if (!Boolean.TRUE.equals(collected.get("comments_requested"))) {
            for (String key : List.of("comments", "comments_complete", "comments_imported", "comments_imported_count")) {
                if (saved.containsKey(key)) metadata.put(key, saved.get(key));
            }
        }
        if (StringUtils.isBlank((String) collected.get("comments_count")) && saved.containsKey("comments")) {
            metadata.put("comments", saved.get("comments"));
        }
        if (saved.getBooleanValue("comments_complete")) metadata.put("comments_complete", true);
    }

    public static boolean hasRequiredAddressData(AddressVideo video, String tags) {
        if (video == null) return false;
        if (tags.contains("视频") && !hasCompleteRecording(video.getVideoPath(), video.getJsonString())) return false;
        if (tags.contains("基本信息") && !AccountInfoFetcher.isRealDouyinId(video.getDouyinId())) return false;
        if (!tags.contains("评论")) return true;
        try {
            JSONObject metadata = JSON.parseObject(video.getJsonString());
            if (metadata == null) return false;
            int expected = VideoCommentsFetcher.parseDouyinCount(metadata.getString("comments"));
            if (expected == 0) return true;
            if (StringUtils.isEmpty(video.getContent()) || "[]".equals(video.getContent())) {
                // The maintenance job moves comments into the comment table.
                // Only explicit archival metadata establishes completeness of an empty source.
                return Boolean.TRUE.equals(metadata.getBoolean("comments_imported"))
                        && ((metadata.getIntValue("comments_imported_count") > 0
                        && Boolean.TRUE.equals(metadata.getBoolean("comments_complete")))
                        || (expected > 0 && metadata.getIntValue("comments_imported_count") >= expected));
            }
            Object comments = JSON.parse(video.getContent());
            if (!(comments instanceof List<?>)) return false;
            // A recorded panel end/limit may have fewer visible comments than its public badge.
            if (Boolean.TRUE.equals(metadata.getBoolean("comments_complete"))) return true;
            return expected > 0 && ((List<?>) comments).size() >= expected;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean hasCompleteRecording(String webPath, String metadata) {
        String local = reusableRecording(webPath);
        if (local == null) return false;
        try {
            JSONObject json = JSON.parseObject(metadata);
            int expected = json == null ? 0 : json.getIntValue("recording_duration_seconds");
            if (expected > 0) RecordingIntegrity.verify(Path.of(local), json.getBooleanValue("recording_is_photo") ? 0 : expected);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    public static boolean hasRequiredVideoData(Video video, String tags) {
        if (video == null) return false;
        AddressVideo data = new AddressVideo();
        data.setVideoPath(video.getVideoPath());
        data.setDouyinId(video.getDouyinId());
        data.setContent(video.getContent());
        data.setJsonString(video.getJsonString());
        return hasRequiredAddressData(data, tags);
    }

    private void saveAddressVideoCopy(AddressVideo source, long videoIndex, String devId, String address) {
        AddressVideo video = new AddressVideo();
        video.setUid(source.getUid());
        video.setVideoIndex(videoIndex);
        video.setDevId(devId);
        video.setAddress(address);
        video.setDouyinId(source.getDouyinId());
        video.setCreateTime(new Date());
        video.setContent(source.getContent());
        video.setVideoPath(source.getVideoPath());
        video.setImagePath(source.getImagePath());
        video.setJsonPath(source.getJsonPath());
        video.setJsonString(source.getJsonString());
        video.setFollowCount(source.getFollowCount());
        video.setFansCount(source.getFansCount());
        video.setLikesCount(source.getLikesCount());
        video.setIpAddress(source.getIpAddress());
        requireVideoWrite(addressVideoService.insertAddressVideo(video), video.getUid());
    }

    private Map<String, Object> buildVideoMapFromAddressVideo(AddressVideo source, int index) {
        Map<String, Object> video = new LinkedHashMap<>();
        video.put("video_index", index + 1);
        video.put("uid", source.getUid());
        video.put("timestamp", LocalDateTime.now().toString());
        video.put("video_path", source.getVideoPath());
        video.put("screenshot_path", source.getImagePath());
        video.put("json_path", source.getJsonPath());

        try {
            if (StringUtils.isNotEmpty(source.getJsonString())) {
                JSONObject json = JSON.parseObject(source.getJsonString());
                video.put("likes_count", json.get("likes"));
                video.put("comments_count", json.get("comments"));
                video.put("share_count", json.get("shares"));
                video.put("collect_count", json.get("collects"));
                video.put("author", json.get("author"));
                video.put("rawTime", json.get("rawTime"));
                video.put("descCon", json.get("descCon"));
            }
        } catch (Exception ignored) {
        }

        List<Map<String, Object>> comments = new ArrayList<>();
        try {
            if (StringUtils.isNotEmpty(source.getContent())) {
                Object parsed = JSON.parse(source.getContent());
                if (parsed instanceof List) {
                    for (Object item : (List<?>) parsed) {
                        if (item instanceof Map) {
                            comments.add((Map<String, Object>) item);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        video.put("comments", comments);
        video.put("totalComments", video.get("comments_count") == null ? comments.size() : video.get("comments_count"));
        return video;
    }

    private long parseLong(Object value) {
        if (value == null) return 0L;

        String str = value.toString().trim();
        if (str.isEmpty()) return 0L;

        try {
            // 纯数字
            if (str.matches("^\\d+$")) {
                return Long.parseLong(str);
            }

            // 万
            if (str.contains("万")) {
                str = str.replace("万", "");
                double num = Double.parseDouble(str);
                return (long) (num * 10_000);
            }

            // 亿
            if (str.contains("亿")) {
                str = str.replace("亿", "");
                double num = Double.parseDouble(str);
                return (long) (num * 100_000_000);
            }

            // 兜底
            return (long) Double.parseDouble(str);

        } catch (Exception e) {
            return 0L;
        }
    }


    static String reusableRecording(String saved) {
        if (saved == null || saved.isBlank()) return null;
        try {
            Path root = Paths.get(DouyinPathUtils.root()).toAbsolutePath().normalize();
            Path path = saved.startsWith("/profile/") ? root.resolve(saved.substring(9)) : Paths.get(saved);
            path = path.toAbsolutePath().normalize();
            return path.startsWith(root) && Files.isRegularFile(path) && Files.size(path) > 0 ? path.toString() : null;
        } catch (Exception e) { return null; }
    }

    private String toWebPath(String fullPath) {
        if (StringUtils.isBlank(fullPath)) return null;

        return DouyinPathUtils.webPath(fullPath);
    }

    private int parseMaxVideos(String count) {
        if (StringUtils.isEmpty(count)) {
            return 0;
        }

        try {
            int maxVideos = Integer.parseInt(count.trim());
            logger.info("解析到作品数量: " + maxVideos);
            return maxVideos;
        } catch (Exception e) {
            logger.warning("作品数量解析失败: " + count);
            return 0;
        }
    }

    // ---------------------------------------------------------
    // ⭐ 主流程：录制所有视频 + 获取评论 + 截图 + 保存数据
    // ---------------------------------------------------------
    private String collectPublisher(String deviceId, String tags) throws InterruptedException {
        if (!enterAuthorProfile()) throw new IllegalStateException("进入发布者主页失败");
        try {
            if (!waitUntilProfilePage() || !isOnProfilePage()) {
                throw new IllegalStateException("发布者主页未加载完成");
            }
            AccountInfoFetcher fetcher = new AccountInfoFetcher((AndroidDriver<MobileElement>) driver,
                    DouyinPathUtils.root(), accountContentService, addressAccountContentService,
                    accountService, douyinTaskService);
            Map<String, Object> result = fetcher.getAccountBasicInfo("2", "0", deviceId, "");
            String id = (String) result.get("id");
            if (!AccountInfoFetcher.isRealDouyinId(id)) {
                throw new IllegalStateException("未识别到发布者真实抖音号，保留视频等待重试");
            }
            douyinTaskService.storeAccountAsync(deviceId, id, result, tags);
            logger.info("已保存发布者主页信息 douyinId=" + id);
            return id;
        } finally {
            driver.navigate().back();
            Thread.sleep(1000);
            // ✅ 关键校验：必须回到视频详情页，否则后续录屏会录到作者主页（时长解析全失败）
            boolean backToVideo = false;
            for (int retry = 0; retry < 3 && !backToVideo; retry++) {
                if (isOnVideoDetailPage()) {
                    backToVideo = true;
                    break;
                }
                logger.warning("发布者主页返回后未回到视频详情页，再次返回（" + (retry + 1) + "/3）");
                driver.navigate().back();
                Thread.sleep(1500);
            }
            if (!backToVideo) {
                throw new IllegalStateException("无法从发布者主页返回视频详情页，停止本轮避免录屏内容错误");
            }
        }
    }

    public List<Map<String, Object>> addressVideosAndComments(String count, String deviceId, String address, String tags) {

        logger.info("开始录制所有视频并获取评论");

        List<Map<String, Object>> allVideoData = new ArrayList<>();
        Set<String> processed = new HashSet<>();
        String safeTags = tags == null ? "" : tags;
//        boolean comprehensiveVideo = safeTags.contains("综合视频");

        int index = 0;
        int maxVideos = parseMaxVideos(count);


        if (maxVideos <= 0) {
            logger.warning("无法解析作品数量，使用默认 100");
            maxVideos = 100;
        }

        logger.info("总共需要处理的视频数量: " + maxVideos);


//        点击进入第一条视频

        // 地点名容易被抖音解析为"XX团购"搜索页，必须在此拦截，避免把团购卡片当视频采集。
        if (exists("//*[@content-desc='去抢购']")
                || exists("//*[contains(@text,'团购') and contains(@text,'搜索')]")) {
            logger.warning("当前落在团购页而非地点视频页，中止本轮等待重试");
            throw new IllegalStateException("落地页为团购页，停止本轮等待重试");
        }
        // 2026-12-08 现场：地点页显示"网络错误/当前无网络/刷新"，页面根本没加载出来。
        // 先 back 关掉错误面板；关掉后通常回到带地点标签的视频详情页，继续采集。
        // 关不掉才中止本轮，避免把错误页当成作品区空跑。
        if (isPoiNetworkErrorPage()) {
            if (dismissPoiNetworkErrorPage()) {
                logger.info("地点页错误面板已关闭，继续按当前视频流采集");
            } else {
                logger.warning("当前落在地点页【网络错误】页面且无法关闭，中止本轮等待重试");
                throw new IllegalStateException("地点详情页网络错误，停止本轮等待重试");
            }
        }

        if (!isOnVideoDetailPage()) {
            // 地点页 RecyclerView 渲染慢（代理网络/模拟器性能），找不到卡片时等待重试
            boolean entered = false;
            for (int retry = 0; retry < 3 && !entered; retry++) {
                if (retry > 0) {
                    logger.warning("地点视频卡片未就绪，等待重试 " + retry + "/3");
                    try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                DouyinOverlayGuard.dismiss(driver);
                entered = goVideoList();
            }
            if (!entered) {
                DouyinAppCrashedException.check(driver, "进入地点视频列表");
                logger.warning("无法进入作品区");
                throw new IllegalStateException("未能进入作品区（地点视频列表未渲染），停止本轮等待重试");
            }
        }
        String uidByCopy = null;
        int sameUidCount = 0;
        // 防护：落地页不是视频页（如误入团购/搜索页）时 UID 会一直为空。
        // 连续多次取不到即中止本轮，避免空跑上千次并长期占用设备。
        int emptyUidStreak = 0;

        while (index < maxVideos) {
            try {
                ensureCrawlActive();
                AnrGuard.recover(driver);
                // 上个视频处理完可能停在主页/私信/合集页，先退回视频详情页再读时长和录制。
                ensureVideoDetailPage(deviceId);
                // 确保最新 PageSource
                driver.getPageSource();
                logger.info("处理第 " + (index + 1) + " 个视频");

                MobileElement descEl = null;
                try {

                    descEl = driver.findElement(
                            By.id("com.ss.android.ugc.aweme:id/desc")
                    );
                } catch (Exception ignored) {
                }

                // ---------- desc（主来源 + 兜底） ----------
                String desc = normalize(safeText(descEl));
                if (desc.contains("广告")) {
                    logger.info("取到视频为 广告 ，跳过");
                    index++;
                    if (!swipeToNextVideo()) break;
                    continue;
                }

                Map<String, Object> uidMap = getVideoUniqueId();
                String uid = (String) uidMap.get("uid");
                String author = (String) uidMap.get("author");
                String rawTime = (String) uidMap.get("rawTime");
                String descCon = (String) uidMap.get("desc");


// UID 为空，直接跳过（非常重要）
                if (uid == null || uid.isEmpty()) {
                    emptyUidStreak++;
                    if (emptyUidStreak == 1) saveUidEmptyDiag(deviceId);
                    if (emptyUidStreak >= 8) {
                        logger.warning("连续 " + emptyUidStreak + " 次未获取到视频 UID，判定落地页非视频页（团购/搜索页？），中止本轮等待重试");
                        throw new IllegalStateException("落地页非视频页，连续取不到 UID，停止本轮等待重试");
                    }
                    logger.info("未获取到视频 UID，跳过（连续 " + emptyUidStreak + " 次）");
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
                emptyUidStreak = 0;

                // ✅ UI 是否变化（必须无条件执行）
                if (uid.equals(uidByCopy)) {
                    sameUidCount++;
                } else {
                    sameUidCount = 0;
                    uidByCopy = uid;
                }

                if (sameUidCount >= 10) {
                    logger.warning("连续 10 次 UID 未变化，判定到底部或卡死");
                    break;
                }

// 内存去重
                if (processed.contains(uid)) {
                    logger.info("视频已在本轮处理过，跳过");
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
// 数据库去重
//                boolean existsInDb = comprehensiveVideo
//                        ? videoService.selectVideoByUId(uid) != null
//                        : addressVideoService.selectAddressVideoByUid(uid) != null;
                if (hasRequiredAddressData(addressVideoService.selectAddressVideo(uid, address), safeTags)) {
                    logger.info("视频已存在数据库，跳过");
                    processed.add(uid); // 可选：避免后面再次查询 DB
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }

// Persist successfully before marking a video as processed.

// ↓↓↓ 这里才是真正的“新视频处理逻辑” ↓↓↓    进入人员主页 进行人员信息获取


                String douyinId = "";
                if (safeTags.contains("基本信息")) {
                    douyinId = collectPublisher(deviceId, safeTags);
                }

//                ===========================================

                // ◆ 保存视频信息
                Map<String, Object> video = new LinkedHashMap<>();
                video.put("video_index", index + 1);
                video.put("uid", uid);
                video.put("comments_requested", tags != null && tags.contains("评论"));
                video.put("author", author);
                video.put("rawTime", rawTime);
                video.put("descCon", descCon);
                video.put("timestamp", LocalDateTime.now().toString());
                video.put("description", getVideoDescription());
                video.put("likes_count", getVideoStat("赞"));
                video.put("comments_count", getVideoStat("评论"));
                video.put("share_count", getShareCount());
                video.put("collect_count", getFavoriteCount());

                if (safeTags.contains("视频")) {
                    //                 ◆ 线程版解析视频时长（增加重试，确保获取到）
                    int duration = 0;
                    int maxRetry = 5;
                    for (int attempt = 1; attempt <= maxRetry; attempt++) {
                        duration = extractVideoDuration(deviceId);
                        Thread.sleep(1000);
                        if (duration > 0) break;
                        logger.info("⚠️ 视频时长获取失败，重试 " + attempt + "/" + maxRetry);
                        Thread.sleep(500); // 等待0.5秒再试
                    }
                    video.put("duration_known", duration > 0);
                    if (duration <= 0) duration = 30; // 解析失败时按 30 秒兜底
                    if (duration > MAX_RECORD_SECONDS) {
                        logger.warning("视频时长 " + duration + " 秒超过单次录制上限，按 "
                                + MAX_RECORD_SECONDS + " 秒录制");
                        duration = MAX_RECORD_SECONDS;
                    }
                    video.put("recording_duration_seconds", duration);
                    logger.info("本次录屏时长: " + duration + " 秒，页面时长已识别=" + video.get("duration_known"));

//                // ◆ 录制视频
                    String videoPath = recordVideoToFile(index, duration, deviceId, douyinId, uid, address, video);
                    video.put("video_path", videoPath);
                } else {
                    video.put("video_path", "");
                }

                // ◆ 截图
                String screenshotPath = saveScreenshot(index);
                video.put("screenshot_path", screenshotPath);

                if (safeTags.contains("评论")) {
                    String commentsCount = (String) video.get("comments_count");
                    logger.info("评论采集开关已开启，当前视频评论数: " + commentsCount);

                    if (!"0".equals(commentsCount)) {
                        // ✅ 此刻 getVideoStat 刚在视频详情页读到"评论N，按钮"，页面状态可靠；
                        //    立即点击评论入口打开面板，避免等待/录屏间隙页面漂移后找不到入口
                        boolean panelReady = false;
                        for (int i = 0; i < 3 && !panelReady; i++) {
                            try {
                                List<MobileElement> btns = driver.findElements(By.xpath(
                                        "//*[starts-with(@content-desc,'评论') and not(contains(@content-desc,'放大'))]"));
                                if (btns.isEmpty()) {
                                    Thread.sleep(1500);
                                    continue;
                                }
                                btns.get(0).click();
                                Thread.sleep(2000);
                                panelReady = true;
                                logger.info("已预点击评论入口");
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            } catch (Exception e) {
                                logger.warning("预点击评论入口失败: " + e.getMessage());
                            }
                        }

                        // 指定保存评论的目录
                        String videosDir = DouyinPathUtils.resolve("videosDir");

                        // 初始化抓取器
                        VideoCommentsFetcher fetcher = new VideoCommentsFetcher(driver, douyinTaskService,
                                accountContentService,
                                addressAccountContentService,
                                accountService);
// 抓取当前视频的全部评论（包含 totalComments + comments + json_path）
                        Map<String, Object> commentResult = fetcher.fetchAllComments("2", address, uid, deviceId, index, videosDir, (String) video.get("comments_count"));
// 取出评论数组
                        List<Map<String, Object>> comments = (List<Map<String, Object>>) commentResult.get("comments");
// 写入视频数据
                        video.put("comments", comments);
                        video.put("json_path", commentResult.get("json_path"));       // ✔ 正确：保存路径字符串
                        video.put("comments_complete", Boolean.TRUE.equals(commentResult.get("complete")));
                        video.put("comments_deferred", Boolean.TRUE.equals(commentResult.get("deferred")));
                        video.put("totalComments", commentResult.get("totalComments")); // ✔ 正确：真实总评论数

                        Thread.sleep(1000); // 等待0.5秒确保下一个视频加载完成
                    } else {
                        // 评论数为 0 或页面暂时未读到评论数时，仍补齐字段，
                        // 避免后续保存逻辑误以为评论处理没有执行。
                        video.put("comments", new ArrayList<Map<String, Object>>());
                        video.put("json_path", "");
                        video.put("totalComments", "0");
                        logger.info("当前视频无可抓取评论，跳过评论详情页");
                    }

                } else {
                    List<Map<String, Object>> comments = new ArrayList<>();
                    video.put("comments", comments);
                    video.put("json_path", "");       // ✔ 正确：保存路径字符串
                    video.put("totalComments", ""); // ✔ 正确：真实总评论数

                }
                ensureCrawlActive();
                saveSingleVideoByAddress(video, deviceId, douyinId, address);
                checkSavedComments(video);
                processed.add(uid);
                allVideoData.add(videoSummary(video));


                logger.info("第 " + (index + 1) + " 个视频" + (Boolean.TRUE.equals(video.get("comments_deferred")) ? "已保存部分评论，稍后续采" : "处理完成"));
                if (Boolean.TRUE.equals(video.get("comments_deferred")) || douyinTaskService.hasWaitingTasks(deviceId)) {
                    logger.info("当前视频已落库，释放设备处理排队的地址/发布者任务");
                    return new CrawlBatch(allVideoData);
                }

                index++;

                // ◆ 滑到下一个视频，确保 UI 渲染完成
                if (!swipeToNextVideo()) break;
                Thread.sleep(500); // 等待0.5秒确保下一个视频加载完成

            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                if (e instanceof DouyinNotReadyException) {
                    // 无障碍连续读不到界面 = 抖音主线程卡死：必须让服务层 force-stop + 重启，
                    // 包装成"未保存完成"只会等 5 分钟继续在同一个卡死进程上重试。
                    throw (DouyinNotReadyException) e;
                }
                logger.log(java.util.logging.Level.SEVERE, "处理视频失败 index=" + index + " device=" + deviceId, e);
                throw new IllegalStateException("视频未保存完成，停止本轮等待重试", e);
            }
        }

        // Driver lifecycle is owned by DouyinVideoService; do not restart shared Appium.

        logger.info("总共处理视频数量: " + allVideoData.size());
        return allVideoData;
    }


    // ---------------------------------------------------------
    // ⭐ 主流程：录制所有视频 + 获取评论 + 截图 + 保存数据
    // ---------------------------------------------------------
    public List<Map<String, Object>> addressZHongHeComments(String count, String deviceId, String address, String tags) {

        logger.info("开始录制所有视频并获取评论");

        List<Map<String, Object>> allVideoData = new ArrayList<>();
        Set<String> processed = new HashSet<>();
        String safeTags = tags == null ? "" : tags;
        boolean comprehensiveVideo = safeTags.contains("综合视频");

        int index = 0;
        int maxVideos = parseMaxVideos(count);


        if (maxVideos <= 0) {
            logger.warning("无法解析作品数量，使用默认 100");
            maxVideos = 100;
        }

        logger.info("总共需要处理的视频数量: " + maxVideos);


//        点击进入第一条视频

        // 地点名容易被抖音解析为"XX团购"搜索页，必须在此拦截，避免把团购卡片当视频采集。
        if (exists("//*[@content-desc='去抢购']")
                || exists("//*[contains(@text,'团购') and contains(@text,'搜索')]")) {
            logger.warning("当前落在团购页而非地点视频页，中止本轮等待重试");
            throw new IllegalStateException("落地页为团购页，停止本轮等待重试");
        }
        // 2026-12-08 现场：地点页显示"网络错误/当前无网络/刷新"，页面根本没加载出来。
        // 先 back 关掉错误面板；关掉后通常回到带地点标签的视频详情页，继续采集。
        // 关不掉才中止本轮，避免把错误页当成作品区空跑。
        if (isPoiNetworkErrorPage()) {
            if (dismissPoiNetworkErrorPage()) {
                logger.info("地点页错误面板已关闭，继续按当前视频流采集");
            } else {
                logger.warning("当前落在地点页【网络错误】页面且无法关闭，中止本轮等待重试");
                throw new IllegalStateException("地点详情页网络错误，停止本轮等待重试");
            }
        }

        if (!isOnVideoDetailPage()) {
            // 地点页 RecyclerView 渲染慢（代理网络/模拟器性能），找不到卡片时等待重试
            boolean entered = false;
            for (int retry = 0; retry < 3 && !entered; retry++) {
                if (retry > 0) {
                    logger.warning("地点视频卡片未就绪，等待重试 " + retry + "/3");
                    try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
                DouyinOverlayGuard.dismiss(driver);
                entered = goVideoList();
            }
            if (!entered) {
                DouyinAppCrashedException.check(driver, "进入地点视频列表");
                logger.warning("无法进入作品区");
                throw new IllegalStateException("未能进入作品区（地点视频列表未渲染），停止本轮等待重试");
            }
        }
        String uidByCopy = null;
        int sameUidCount = 0;
        // 防护：落地页不是视频页（如误入团购/搜索页）时 UID 会一直为空。
        // 连续多次取不到即中止本轮，避免空跑上千次并长期占用设备。
        int emptyUidStreak = 0;

        while (index < maxVideos) {
            try {
                ensureCrawlActive();
                AnrGuard.recover(driver);
                // 上个视频处理完可能停在主页/私信/合集页，先退回视频详情页再读时长和录制。
                ensureVideoDetailPage(deviceId);
                // 确保最新 PageSource
                driver.getPageSource();
                logger.info("处理第 " + (index + 1) + " 个视频");

                MobileElement descEl = null;
                try {

                    descEl = driver.findElement(
                            By.id("com.ss.android.ugc.aweme:id/desc")
                    );
                } catch (Exception ignored) {
                }

                // ---------- desc（主来源 + 兜底） ----------
                String desc = normalize(safeText(descEl));
                if (desc.contains("广告")) {
                    logger.info("取到视频为 广告 ，跳过");
                    index++;
                    if (!swipeToNextVideo()) break;
                    continue;
                }

                Map<String, Object> uidMap = getVideoUniqueId();
                String uid = (String) uidMap.get("uid");
                String author = (String) uidMap.get("author");
                String rawTime = (String) uidMap.get("rawTime");
                String descCon = (String) uidMap.get("desc");


// UID 为空，直接跳过（非常重要）
                if (uid == null || uid.isEmpty()) {
                    emptyUidStreak++;
                    if (emptyUidStreak == 1) saveUidEmptyDiag(deviceId);
                    if (emptyUidStreak >= 8) {
                        logger.warning("连续 " + emptyUidStreak + " 次未获取到视频 UID，判定落地页非视频页（团购/搜索页？），中止本轮等待重试");
                        throw new IllegalStateException("落地页非视频页，连续取不到 UID，停止本轮等待重试");
                    }
                    logger.info("未获取到视频 UID，跳过（连续 " + emptyUidStreak + " 次）");
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
                emptyUidStreak = 0;

                // ✅ UI 是否变化（必须无条件执行）
                if (uid.equals(uidByCopy)) {
                    sameUidCount++;
                } else {
                    sameUidCount = 0;
                    uidByCopy = uid;
                }

                if (sameUidCount >= 10) {
                    logger.warning("连续 10 次 UID 未变化，判定到底部或卡死");
                    break;
                }

// 内存去重
                if (processed.contains(uid)) {
                    logger.info("视频已在本轮处理过，跳过");
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }
// 数据库去重
                if (hasRequiredAddressData(addressVideoService.selectAddressVideo(uid, address), safeTags)) {
                    logger.info("视频已存在数据库，跳过");
                    processed.add(uid); // 可选：避免后面再次查询 DB
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }

                AddressVideo existingAddressVideo = addressVideoService.selectAddressVideoByUid(uid);
                if (hasRequiredAddressData(existingAddressVideo, safeTags)) {
                    Map<String, Object> video = buildVideoMapFromAddressVideo(existingAddressVideo, index);
                    allVideoData.add(videoSummary(video));
                    saveAddressVideoCopy(existingAddressVideo, index + 1L, deviceId, address);
                    logger.info("视频已存在其他地址，复用已有数据保存到当前地址");
                    processed.add(uid);
                    if (!swipeToNextVideo()) break;
                    index++;
                    continue;
                }

// Persist successfully before marking a video as processed.

// ↓↓↓ 这里才是真正的“新视频处理逻辑” ↓↓↓    进入人员主页 进行人员信息获取


                String douyinId = "";
                if (safeTags.contains("基本信息")) {
                    douyinId = collectPublisher(deviceId, safeTags);
                }

//                ===========================================

                // ◆ 保存视频信息
                Map<String, Object> video = new LinkedHashMap<>();
                video.put("video_index", index + 1);
                video.put("uid", uid);
                video.put("comments_requested", tags != null && tags.contains("评论"));
                video.put("author", author);
                video.put("rawTime", rawTime);
                video.put("descCon", descCon);
                video.put("timestamp", LocalDateTime.now().toString());
                video.put("description", getVideoDescription());
                video.put("likes_count", getVideoStat("赞"));
                video.put("comments_count", getVideoStat("评论"));
                video.put("share_count", getShareCount());
                video.put("collect_count", getFavoriteCount());

                if (safeTags.contains("视频")) {
                    //                 ◆ 线程版解析视频时长（增加重试，确保获取到）
                    int duration = 0;
                    int maxRetry = 5;
                    for (int attempt = 1; attempt <= maxRetry; attempt++) {
                        duration = extractVideoDuration(deviceId);
                        Thread.sleep(1000);
                        if (duration > 0) break;
                        logger.info("⚠️ 视频时长获取失败，重试 " + attempt + "/" + maxRetry);
                        Thread.sleep(500); // 等待0.5秒再试
                    }
                    video.put("duration_known", duration > 0);
                    if (duration <= 0) duration = 30; // 解析失败时按 30 秒兜底
                    if (duration > MAX_RECORD_SECONDS) {
                        logger.warning("视频时长 " + duration + " 秒超过单次录制上限，按 "
                                + MAX_RECORD_SECONDS + " 秒录制");
                        duration = MAX_RECORD_SECONDS;
                    }
                    video.put("recording_duration_seconds", duration);
                    logger.info("本次录屏时长: " + duration + " 秒，页面时长已识别=" + video.get("duration_known"));

//                // ◆ 录制视频
                    String videoPath = recordVideoToFile(index, duration, deviceId,
                            comprehensiveVideo ? address : douyinId, uid, address, video);
                    video.put("video_path", videoPath);
                } else {
                    video.put("video_path", "");
                }

                // ◆ 截图
                String screenshotPath = saveScreenshot(index);
                video.put("screenshot_path", screenshotPath);

                if (safeTags.contains("评论")) {

                    if (!"0".equals(video.get("comments_count"))) {
                        // 指定保存评论的目录
                        String videosDir = DouyinPathUtils.resolve("videosDir");

                        // 初始化抓取器
                        VideoCommentsFetcher fetcher = new VideoCommentsFetcher(driver, douyinTaskService,
                                accountContentService,
                                addressAccountContentService,
                                accountService);
// 抓取当前视频的全部评论（包含 totalComments + comments + json_path）
                        Map<String, Object> commentResult = fetcher.fetchAllComments(comprehensiveVideo ? "1" : "2", address, uid, deviceId, index, videosDir, (String) video.get("comments_count"));
// 取出评论数组
                        List<Map<String, Object>> comments = (List<Map<String, Object>>) commentResult.get("comments");
// 写入视频数据
                        video.put("comments", comments);
                        video.put("json_path", commentResult.get("json_path"));       // ✔ 正确：保存路径字符串
                        video.put("comments_complete", Boolean.TRUE.equals(commentResult.get("complete")));
                        video.put("comments_deferred", Boolean.TRUE.equals(commentResult.get("deferred")));
                        video.put("totalComments", commentResult.get("totalComments")); // ✔ 正确：真实总评论数

                        Thread.sleep(1000); // 等待0.5秒确保下一个视频加载完成
                    }

                } else {
                    List<Map<String, Object>> comments = new ArrayList<>();
                    video.put("comments", comments);
                    video.put("json_path", "");       // ✔ 正确：保存路径字符串
                    video.put("totalComments", ""); // ✔ 正确：真实总评论数

                }
                ensureCrawlActive();
                saveSingleVideoByAddress(video, deviceId, douyinId, address);
                checkSavedComments(video);
                processed.add(uid);
                allVideoData.add(videoSummary(video));


                logger.info("第 " + (index + 1) + " 个视频" + (Boolean.TRUE.equals(video.get("comments_deferred")) ? "已保存部分评论，稍后续采" : "处理完成"));
                if (Boolean.TRUE.equals(video.get("comments_deferred")) || douyinTaskService.hasWaitingTasks(deviceId)) {
                    logger.info("当前视频已落库，释放设备处理排队的地址/发布者任务");
                    return new CrawlBatch(allVideoData);
                }

                index++;

                // ◆ 滑到下一个视频，确保 UI 渲染完成
                if (!swipeToNextVideo()) break;
                Thread.sleep(500); // 等待0.5秒确保下一个视频加载完成

            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                if (e instanceof DouyinNotReadyException) {
                    // 无障碍连续读不到界面 = 抖音主线程卡死：必须让服务层 force-stop + 重启，
                    // 包装成"未保存完成"只会等 5 分钟继续在同一个卡死进程上重试。
                    throw (DouyinNotReadyException) e;
                }
                logger.log(java.util.logging.Level.SEVERE, "处理视频失败 index=" + index + " device=" + deviceId, e);
                throw new IllegalStateException("视频未保存完成，停止本轮等待重试", e);
            }
        }

        // Driver lifecycle is owned by DouyinVideoService; do not restart shared Appium.

        logger.info("总共处理视频数量: " + allVideoData.size());
        return allVideoData;
    }


}
