package com.phone.module.service;

import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.phone.adb.AccountInfoFetcherVoid;
import com.phone.adb.AndroidCollector;
import com.phone.adb.CrawlBatch;
import com.phone.adb.DouyinAppCrashedException;
import com.phone.adb.DouyinAddressCrawler;
import com.phone.adb.DouyinCrawler;
import com.phone.adb.DeviceHealthGuard;
import com.phone.adb.DouyinLoginRequiredException;
import com.phone.adb.DouyinNotReadyException;
import com.phone.adb.EmulatorRuntime;
import com.phone.adb.PlaceMockLocationHelper;
import com.phone.adb.SearchThrottledException;
import com.phone.adb.XPathRegistry;
import com.phone.common.utils.StringUtils;
import com.phone.module.domain.*;
import io.appium.java_client.MobileElement;
import io.appium.java_client.TouchAction;
import io.appium.java_client.android.Activity;
import io.appium.java_client.android.AndroidDriver;
import io.appium.java_client.touch.WaitOptions;
import io.appium.java_client.touch.offset.PointOption;
import org.openqa.selenium.By;
import org.openqa.selenium.Dimension;
import org.openqa.selenium.Rectangle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.logging.Logger;

@Service
public class DouyinVideoService {

    private static final Logger logger = Logger.getLogger(DouyinVideoService.class.getName());

    /**
     * 任务完成判定是否只看"已保存条数 vs 页面作品数"。
     *
     * <p>默认 true（用户口径）。抖音角标里的评论数包含折叠/已删除/仅好友可见，
     * 实际能采到的条目天然少于角标，用"每条数据都齐全"当门槛会让已经采干净的任务
     * 永远停在待执行、反复重试。需要严格核验的场合设 {@code DOUYIN_COMPLETE_BY_COUNT=false}。</p>
     */
    private static final boolean COMPLETE_BY_COUNT = flag("DOUYIN_COMPLETE_BY_COUNT", true);

    /** 「前六条」任务的条数上限：人员任务最多采主页前 6 个作品。 */
    private static final int FIRST_SIX_LIMIT = 6;

    private static boolean flag(String name, boolean fallback) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) value = System.getenv(name);
        if (value == null || value.isBlank()) return fallback;
        String v = value.trim().toLowerCase();
        if ("true".equals(v) || "1".equals(v) || "yes".equals(v) || "on".equals(v)) return true;
        if ("false".equals(v) || "0".equals(v) || "no".equals(v) || "off".equals(v)) return false;
        return fallback;
    }

    @Autowired
    private IVideoTagsService videoTagsService;
    @Autowired
    private DouyinTaskService douyinTaskService;
    @Autowired
    private IAddressVideoService addressVideoService;
    @Autowired
    private IVideoService videoService;
    @Autowired
    private IAccountContentService accountContentService;
    @Autowired
    private IAccountService accountService;
    @Autowired
    private IAddressAccountContentService addressAccountContentService;
    @Autowired
    private IRunLogService runLogService;
    /**
     * 用于 DB 写入
     */

    /**
     * 异步入口
     */
    @Autowired
    private DeviceLeaseService deviceLeases;

    @Autowired
    private CollectionTaskExecutor collectionExecutor;

    public void asyncCrawlTask(String devId, String accountName, VideoTags tags, String lockKey, String token) {
        collectionExecutor.submit(devId,()->executeCrawlTask(devId,accountName,tags,lockKey,token));
    }

    private void executeCrawlTask(String devId, String accountName, VideoTags tags, String lockKey, String token) {
        RunLog runLog = new RunLog();
        runLog.setDevId(devId);
        runLog.setDouyinId(accountName);
        runLog.setType("采集");
        logger.info("开始采集 task=" + tags.getId() + " device=" + devId + " target=" + accountName);
        try (AutoCloseable lease = deviceLeases.keepAlive(lockKey, token)) {
            List<Map<String, Object>> result = crawlSingleAccount(devId, accountName,
                    tags.getTags(), tags.getAddress());
            if (result == null || Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("采集未完成，保留已保存数据等待重试");
            }
            if (result instanceof CrawlBatch) {
                tags.setStatus("0");
                tags.setRunNum(Math.max(0L, (tags.getRunNum() == null ? 1L : tags.getRunNum()) - 1L));
                DeviceHealthGuard.recordSuccess(devId);
                runLog.setRuningDetail(accountName + "本轮已保存=" + result.size() + "，让出设备处理排队任务，稍后继续");
                logger.info(runLog.getRuningDetail());
                return;
            }
            Account query = new Account();
            query.setDouyinId(accountName);
            List<Account> accounts = accountService.selectAccountList(query);
            int expected = accounts.isEmpty() ? 0 : getUserWorksCount(accounts.get(0).getJsonString());
            String options = tags.getTags() == null ? "" : tags.getTags();
            boolean searchTarget = options.contains("地址") || options.contains("附近") || options.contains("综合视频");
            boolean firstSixTask = !searchTarget && options.contains("前六条");
            if (firstSixTask && expected > 0) expected = Math.min(expected, 6);
            long saved = searchTarget ? addressVideoService.countAddressVideos(accountName)
                    : videoService.countVideos(accountName);
            // 主页作品数没解析出来（works_count=0/缺失）时，前六条按 6 条封顶兜底：
            // 否则 expected 恒为 0，canVerify 永远 false，采满 6 条也会被判"未确认完整"，
            // 每轮重试都白跑一次（cxldb001 task=472 就是这么卡住的）。
            if (firstSixTask && expected <= 0 && saved >= FIRST_SIX_LIMIT) expected = FIRST_SIX_LIMIT;
            boolean canVerify = expected > 0 && saved >= expected;
            long verified = canVerify ? (searchTarget ? countCompleteAddressVideos(accountName, options)
                    : countCompleteAccountVideos(accountName, options)) : 0;
            boolean verifiedEnough = canVerify && verified >= expected;
            // 完成判定口径（用户 2026-12-07 明确）：**人员任务条数和页面作品数一致就是已完成**。
            // 例：dyee1odajsyy 页面只有 2 条作品、库里也存了 2 条，评论 36/38（抖音显示
            // "暂时没有更多了"，剩下 2 条是折叠/已删除/仅好友可见），核验永远差 2 条，
            // 任务就一直卡在待执行，每次重试还要重新搜索这个人，把搜索配额烧穿。
            // 注意范围：只放宽「人员/前六条」任务；地址/综合视频任务的核验必须保留——
            // 那里的核验用来发现"条数够了但评论大面积缺失"（见 rowCountDoesNotHideMissingComments）。
            boolean complete = (searchTarget || !COMPLETE_BY_COUNT) ? verifiedEnough : canVerify;
            // 走到这里说明设备与抖音都正常，解除熔断计数。
            DeviceHealthGuard.recordSuccess(devId);
            tags.setStatus(complete ? "2" : "3");
            String verifyNote = !canVerify ? "待核验"
                    : verified + "/" + expected + (verifiedEnough ? "" : "（差 " + (expected - verified)
                    + " 条，多为折叠/已删除/仅好友可见评论）");
            runLog.setRuningDetail(accountName + "本轮新增=" + result.size() + "，已保存=" + saved
                    + "，已核验=" + verifyNote
                    + "，页面目标=" + expected + (complete
                    ? (verifiedEnough ? "，采集完成" : "，条数已达标，采集完成")
                    : "，未确认完整，等待重试"));
            logger.info("采集结果 task=" + tags.getId() + " device=" + devId + " " + runLog.getRuningDetail());
        } catch (DouyinLoginRequiredException e) {
            tags.setStatus("3");
            if (tags.getRunNum() != null && tags.getRunNum() > 0) {
                tags.setRunNum(tags.getRunNum() - 1L);
            }
            runLog.setRuningDetail(accountName + "采集中断：" + e.getMessage());
            logger.warning("task=" + tags.getId() + " device=" + devId + " " + e.getMessage());
        } catch (DouyinAppCrashedException e) {
            // 抖音进程崩溃（雷电 houdini 翻译层 SIGSEGV）：不是账号的问题，但也不能抵消重试次数，
            // 否则崩溃循环里会被无限重发。这里如实记一次失败，交给 5 分钟回收规则降频重试。
            tags.setStatus("3");
            DeviceHealthGuard.recordFailure(devId, "抖音崩溃");
            runLog.setRuningDetail(accountName + "采集中断：" + e.getMessage());
            logger.warning("task=" + tags.getId() + " device=" + devId + " " + e.getMessage());
        } catch (DouyinNotReadyException e) {
            // 抖音没回到首页（卡在启动闪屏/界面读不到/停在其它页面）：属于设备环境问题，
            // 不是账号的问题，也不抵消重试次数，靠 5 分钟回收规则降频重试。
            tags.setStatus("3");
            DeviceHealthGuard.recordFailure(devId, "抖音首页未就绪");
            runLog.setRuningDetail(accountName + "采集中断：" + e.getMessage());
            logger.warning("task=" + tags.getId() + " device=" + devId + " " + e.getMessage());
        } catch (SearchThrottledException e) {
            // 搜索风控：本轮不做任何搜索，退回待执行并抵消本次重试计数，冷却结束后再跑。
            tags.setStatus("3");
            if (tags.getRunNum() != null && tags.getRunNum() > 0) {
                tags.setRunNum(tags.getRunNum() - 1L);
            }
            runLog.setRuningDetail(accountName + "搜索已暂停：" + e.getMessage());
            logger.warning("task=" + tags.getId() + " device=" + devId + " " + e.getMessage());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            tags.setStatus("3");
            runLog.setRuningDetail(accountName + "采集中断: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            logger.log(java.util.logging.Level.SEVERE, "采集失败 task=" + tags.getId() + " device=" + devId, e);
        } finally {
            try {
                if (tags.getId() != null) videoTagsService.updateVideoTags(tags);
                runLogService.insertRunLog(runLog);
            } finally {
                deviceLeases.release(lockKey, token);
            }
        }
    }

    private long countCompleteAddressVideos(String address, String options) {
        return addressVideoService.selectCrawledVideosAtAddress(address).stream()
                .filter(video -> StringUtils.isNotBlank(video.getUid()))
                .filter(video -> AccountInfoFetcherVoid.hasRequiredAddressData(video, options))
                .map(AddressVideo::getUid).distinct().count();
    }

    private long countCompleteAccountVideos(String name, String options) {
        Video query = new Video();
        query.setDouyinId(name);
        boolean firstSix = options.contains("前六条");
        return videoService.selectVideoList(query).stream()
                .filter(video -> StringUtils.isNotBlank(video.getUid()))
                .filter(video -> !firstSix || (video.getVideoIndex() != null
                        && video.getVideoIndex() >= 1 && video.getVideoIndex() <= 6))
                .filter(video -> AccountInfoFetcherVoid.hasRequiredVideoData(video, options))
                .map(Video::getUid).distinct().count();
    }

    /**
     * 「前六条」任务是否已经没有任何要采的东西了。
     *
     * <p>判定口径与收尾时的 {@code complete} 完全一致，避免"提前跳过"和"最终核验"两套标准打架：
     * 页面目标（作品数，封顶 6）、已保存、已核验三个数都要满足，且页面目标必须已知（&gt;0），
     * 否则收尾时 {@code canVerify} 为 false，任务会被置回待执行，变成每次都白跑一遍。
     * 作品本身不足 6 条的账号（例如只有 2 条）不在这里拦，交给正常流程采完再判完成。</p>
     */
    private boolean firstSixAlreadyComplete(String accountName, String options) {
        if (!options.contains("前六条")) return false;
        // 地址/综合视频任务走另一条链路，不受前六条限制。
        if (options.contains("地址") || options.contains("附近") || options.contains("综合视频")) return false;
        Account query = new Account();
        query.setDouyinId(accountName);
        List<Account> accounts = accountService.selectAccountList(query);
        int expected = accounts.isEmpty() ? 0 : getUserWorksCount(accounts.get(0).getJsonString());
        // 两个口径都要满足：收尾时用的是去重计数，提前跳过时按严格计数判断更宽松，
        // 只满足一个就会出现"每次都跳过、却永远判不成完成"的空转。
        long savedStrict = videoService.countVideosStrict(accountName);
        long saved = videoService.countVideos(accountName);
        if (expected > 0) {
            expected = Math.min(expected, FIRST_SIX_LIMIT);
        } else if (savedStrict >= FIRST_SIX_LIMIT) {
            // 主页作品数没解析出来时，前六条按 6 条封顶兜底，避免已采满还每轮重试。
            expected = FIRST_SIX_LIMIT;
        } else {
            return false;
        }
        if (savedStrict < expected || saved < expected) return false;
        long verified = countCompleteAccountVideos(accountName, options);
        // 与收尾判定保持一致：默认只看条数（COMPLETE_BY_COUNT），只有切到严格模式才要求核验也达标。
        if (!COMPLETE_BY_COUNT && verified < expected) return false;
        logger.info("「前六条」已采满（已保存=" + saved + "，已核验=" + verified
                + "，页面目标=" + expected + "），跳过设备采集直接结束 task=" + accountName);
        return true;
    }

    public static int getRealWorksCount(String jsonString) {
        return getUserWorksCount(jsonString);
    }

    public static int getUserWorksCount(String jsonString) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> map = mapper.readValue(
                    jsonString,
                    new TypeReference<Map<String, Object>>() {
                    }
            );

            // ① 先拿 works_count
            int worksCount = Optional.ofNullable(map.get("works_count"))
                    .map(Object::toString)
                    .map(Integer::parseInt)
                    .orElse(0);

            return worksCount;

        } catch (Exception e) {
            logger.warning("解析 works_count 失败: " + e.getMessage());
            return 0;
        }
    }

    /**
     * 单设备抓取（修复版：解决 socket hang up 错误）
     */
    public List<Map<String, Object>> crawlSingleAccount(String devId, String accountName, String tags, String address) {
        AndroidDriver<MobileElement> driver = null;
        tags = tags == null ? "" : tags;

        // 「前六条」已经采满而且数据都齐了：连设备都不用碰，直接返回空结果结束。
        // 之前这种情况仍要搜索一次、点进主页、再一个个点开作品确认"已存在"，
        // 一个任务白烧 40~90 秒搜索配额和一次主页访问，用户看到的就是
        // "「前六条」名额已满，跳过新作品…" 反复刷屏。
        if (firstSixAlreadyComplete(accountName, tags)) {
            return new ArrayList<>();
        }

        try {
            AndroidCollector collector = AndroidCollector.current();
            if (!collector.isOnline(devId)) {
                throw new IllegalStateException(EmulatorRuntime.isEmulatorSerial(devId)
                        ? "模拟器未在线或未授权，请先运行 ./run-ldplayer.ps1 启动雷电实例: " + devId
                        : "设备未在线或未授权: " + devId);
            }
            int retryCount = 0;
            while (retryCount < 3) { // 最多重试3次：仅对会话创建的瞬时失败有效
                try {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException("驱动创建已取消");
                    retryCount++;
                    driver = collector.connect(devId);
                    break;
                } catch (Exception e) {
                    if (e instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("驱动创建已取消", e);
                    }
                    // Appium 未启动/端口不通、设备离线都属于确定性问题，重试只会白等 4 秒。
                    if (e instanceof java.io.IOException) {
                        throw new IllegalStateException("驱动创建失败: " + e.getMessage(), e);
                    }
                    if (retryCount >= 3) {
                        throw new RuntimeException("驱动创建失败（已重试3次）: " + e.getMessage(), e);
                    }
                    logger.warning("驱动连接失败，将重试 device=" + devId + " attempt=" + retryCount
                            + " error=" + e.getClass().getSimpleName() + ": " + e.getMessage());
                    Thread.sleep(2000);
                }
            }
//            // 隐式等待，提升元素查找稳定性
//            driver.manage().timeouts().implicitlyWait(10, java.util.concurrent.TimeUnit.SECONDS);

            // ========== 原有业务逻辑：完全保留，无修改 ==========
            if (tags.contains("地址")) {
                DouyinAddressCrawler crawler = new DouyinAddressCrawler(driver);
                if (!crawler.startDouyin()) return null;
                if (!crawler.searchAndEnterAddress(accountName)) return null;

                AccountInfoFetcherVoid fetcher = new AccountInfoFetcherVoid(driver,
                        videoService,
                        addressVideoService,
                        douyinTaskService,
                        accountContentService,
                        addressAccountContentService,
                        accountService
                );

                Account account = new Account();
                account.setDouyinId(accountName);
                List<Account> lists = accountService.selectAccountList(account);
                String workesCount = "15"; // 兜底默认值，避免空值

                if (lists != null && lists.size() > 0) {
                    account = lists.get(0);
                    String json = account.getJsonString();
                    if (StringUtils.isNotBlank(json)) {
                        JSONObject obj = JSONObject.parseObject(json);
                        workesCount = obj.getString("works_count");
                    }
                } else {
                    // 基础信息查询
                    Map<String, Object> result = crawler.fetchAccountInfo();
                    douyinTaskService.storeAccountAsync(devId, accountName, result, tags);
                    workesCount = StringUtils.isNotBlank((String) result.get("works_count"))
                            ? (String) result.get("works_count")
                            : "15";
                }

                Thread.sleep(800); // 页面稳定
                // 判断并点击“地点内容数量”
                if (clickAddressContentIfPresent(driver)) {
                    logger.info("已进入地点内容列表页");
                    Thread.sleep(800); // 页面稳定
                } else {
                    // 未找到“地点内容数量”时不能连续返回：
                    // 当前仍可能在地点页/地点视频列表，后面的 addressVideosAndComments
                    // 会继续通过新版 rej/dp7/cover 定位进入第一条视频。
                    logger.warning("未找到地点内容数量，保留当前页面并使用视频卡片兜底定位");
                    Thread.sleep(800);
                }

                return fetcher.addressVideosAndComments(workesCount, devId, accountName, tags);

            } else if (tags.contains("综合视频")) {
                DouyinAddressCrawler crawler = new DouyinAddressCrawler(driver);
                if (!crawler.startDouyin()) return null;
                if (!crawler.searchAndEnterVideoTab(accountName)) return null;

                AccountInfoFetcherVoid fetcher = new AccountInfoFetcherVoid(driver,
                        videoService,
                        addressVideoService,
                        douyinTaskService,
                        accountContentService,
                        addressAccountContentService,
                        accountService
                );

                String workesCount = getStoredWorksCount(accountName);
                if (!StringUtils.isNotBlank(workesCount)) {
                    int[] videoCountResult = countSearchVideosUntilNoMore(driver);
                    workesCount = String.valueOf(videoCountResult[0] > 0 ? videoCountResult[0] : 100);
                    logger.info("综合视频列表统计数量: " + workesCount);

                    Map<String, Object> result = buildComprehensiveVideoAccountInfo(accountName, workesCount);
                    douyinTaskService.storeAccountAsync(devId, accountName, result, tags);

                    // 统计到底后原地回滚到列表顶部，不再重新搜索：重复搜索是搜索风控的主要来源。
                    scrollSearchBackToTop(driver, videoCountResult[1]);
                } else {
                    logger.info("使用已保存的综合视频数量: " + workesCount);
                }

                Thread.sleep(800); // 页面稳定

                if (!clickFirstSearchVideoIfPresent(driver)) {
                    logger.warning("click first search video failed");
                    return null;
                }
                Thread.sleep(1500);


                return fetcher.addressZHongHeComments(workesCount, devId, accountName, tags);

            } else if (tags.contains("附近")) {

                if (StringUtils.isNotEmpty(address)) {
                    if (!startPlaceMockLocation(driver, devId, address)) {
                        logger.warning("全国模拟定位启动失败，address=" + address);
                        return null;
                    }
                }

                DouyinAddressCrawler crawler = new DouyinAddressCrawler(driver);
                if (!crawler.startDouyin()) return null;

                AccountInfoFetcherVoid fetcher = new AccountInfoFetcherVoid(driver,
                        videoService,
                        addressVideoService,
                        douyinTaskService,
                        accountContentService,
                        addressAccountContentService,
                        accountService
                );

                Thread.sleep(1000);
                if (!swipeLeftToNearbyVideoFeed(driver)) {
                    logger.warning("swipe left to nearby video feed failed");
                    return null;
                }
                Thread.sleep(1000);

                Dimension size = driver.manage().window().getSize();
                tapPoint(driver, size.getWidth() / 2, size.getHeight() / 2);
                Thread.sleep(1000);
                return fetcher.addressVideosAndComments(String.valueOf(Integer.MAX_VALUE), devId, accountName, tags);

            } else {
                DouyinCrawler crawler = new DouyinCrawler(driver,
                        accountContentService,
                        addressAccountContentService,
                        accountService, douyinTaskService);
                if (!crawler.startDouyin()) return null;
                if (!crawler.searchAndEnterAccount(accountName)) return null;

                AccountInfoFetcherVoid fetcher = new AccountInfoFetcherVoid(driver,
                        videoService,
                        addressVideoService,
                        douyinTaskService,
                        accountContentService,
                        addressAccountContentService,
                        accountService);

                // 基础信息查询
                if (tags.contains("基本信息")) {
                    Map<String, Object> result = crawler.fetchAccountInfo("1", "1", devId, accountName);
                    douyinTaskService.storeAccountAsync(devId, accountName, result, tags);
                }

                return fetcher.recordAllVideosAndComments(devId, accountName, tags);
            }

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("采集过程异常: " + e.getMessage(), e);
        } finally {
            // ========== 修复：优雅关闭驱动，避免端口残留 ==========
            closeDriverQuietly(driver);
        }
    }

    /**
     * 如果存在“地点内容数量”，则点击进入地点内容页
     */
    private boolean clickAddressContentIfPresent(AndroidDriver<MobileElement> driver) {
        for (String xp : XPathRegistry.ADDRESS_COUNT_XPATHS) {
            try {
                List<MobileElement> elements = driver.findElements(By.xpath(xp));
                if (elements.isEmpty()) continue;

                MobileElement countText = elements.get(0);
                tapCenter(driver, countText);
                logger.warning("⚠ 使用兜底方式点击地点内容文本");
                return true;

            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private void closeDriverQuietly(AndroidDriver<MobileElement> driver) {
        if (driver == null) {
            return;
        }

        try {
            driver.stopRecordingScreen();
        } catch (Exception e) {
            logger.fine("stop recording ignored: " + e.getMessage());
        }

        try {
            driver.quit();
        } catch (Exception e) {
            logger.warning("关闭驱动时异常：" + e.getMessage());
        }
    }

    private MobileElement findClickableParent(AndroidDriver<MobileElement> driver, MobileElement el, int maxLevel) {
        MobileElement current = el;
        for (int i = 0; i < maxLevel; i++) {
            try {
                if ("true".equals(current.getAttribute("clickable"))) return current;
                current = (MobileElement) current.findElement(By.xpath(".."));
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private boolean startPlaceMockLocation(AndroidDriver<MobileElement> driver, String devId, String address) {
        try {
            if (!PlaceMockLocationHelper.configureMockLocationApp(devId)) {
                return false;
            }

            driver.startActivity(new Activity(PlaceMockLocationHelper.PACKAGE_NAME, PlaceMockLocationHelper.MAIN_ACTIVITY));
            Thread.sleep(2500);
            clickByAnyText(driver, "允许", "同意", "确定", "始终允许");

            if (!inputPlaceMockAddress(driver, address)) {
                logger.warning("全国模拟定位输入地址失败: " + address);
                return false;
            }

            if (!clickByAnyText(driver, "搜索")) {
                logger.warning("全国模拟定位点击搜索失败");
                return false;
            }

            Thread.sleep(2000);
            if (!clickPlaceMockSearchResult(driver, address)) {
                logger.warning("全国模拟定位选择搜索结果失败: " + address);
                return false;
            }

            Thread.sleep(1000);
            if (!clickByAnyText(driver, "开始模拟", "开始", "模拟")) {
                logger.warning("全国模拟定位点击开始模拟失败");
                return false;
            }

            Thread.sleep(1200);
            logger.info("全国模拟定位已启动: " + address);
            return true;
        } catch (Exception e) {
            logger.warning("全国模拟定位流程异常: " + e.getMessage());
            return false;
        }
    }

    private boolean inputPlaceMockAddress(AndroidDriver<MobileElement> driver, String address) {
        String[] xpaths = {
                "//android.widget.EditText",
                "//*[@class='android.widget.EditText']",
                "//*[contains(@text,'输入') or contains(@text,'地名') or contains(@content-desc,'输入') or contains(@content-desc,'地名')]"
        };

        for (String xpath : xpaths) {
            try {
                List<MobileElement> elements = driver.findElements(By.xpath(xpath));
                for (MobileElement element : elements) {
                    if (!element.isDisplayed()) continue;

                    tapCenter(driver, element);
                    try {
                        element.clear();
                    } catch (Exception ignored) {
                    }
                    element.sendKeys(address);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        try {
            Dimension size = driver.manage().window().getSize();
            tapPoint(driver, size.getWidth() / 2, (int) (size.getHeight() * 0.16));
            driver.getKeyboard().sendKeys(address);
            return true;
        } catch (Exception e) {
            logger.warning("全国模拟定位兜底输入失败: " + e.getMessage());
            return false;
        }
    }

    private boolean clickPlaceMockSearchResult(AndroidDriver<MobileElement> driver, String address) {
        String addressLiteral = xpathLiteral(address);
        String[] xpaths = {
                "//*[contains(@text," + addressLiteral + ") or contains(@content-desc," + addressLiteral + ")]",
                "//android.widget.TextView[@clickable='true']",
                "//*[@clickable='true' and not(contains(@text,'搜索')) and not(contains(@text,'开始'))]"
        };

        for (String xpath : xpaths) {
            try {
                List<MobileElement> elements = driver.findElements(By.xpath(xpath));
                for (MobileElement element : elements) {
                    if (!element.isDisplayed()) continue;

                    Rectangle rect = element.getRect();
                    if (rect.getY() < 180 || rect.getHeight() <= 0 || rect.getWidth() <= 0) {
                        continue;
                    }

                    MobileElement clickable = findClickableParent(driver, element, 4);
                    tapCenter(driver, clickable != null ? clickable : element);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        try {
            Dimension size = driver.manage().window().getSize();
            tapPoint(driver, size.getWidth() / 2, (int) (size.getHeight() * 0.36));
            return true;
        } catch (Exception e) {
            logger.warning("全国模拟定位兜底选择结果失败: " + e.getMessage());
            return false;
        }
    }

    private boolean clickByAnyText(AndroidDriver<MobileElement> driver, String... texts) {
        StringBuilder xpath = new StringBuilder("//*[");
        for (int i = 0; i < texts.length; i++) {
            if (i > 0) {
                xpath.append(" or ");
            }
            String literal = xpathLiteral(texts[i]);
            xpath.append("contains(@text,").append(literal).append(") or contains(@content-desc,").append(literal).append(")");
        }
        xpath.append("]");

        try {
            List<MobileElement> elements = driver.findElements(By.xpath(xpath.toString()));
            for (MobileElement element : elements) {
                if (!element.isDisplayed()) continue;

                Rectangle rect = element.getRect();
                if (rect.getHeight() <= 0 || rect.getWidth() <= 0) {
                    continue;
                }

                MobileElement clickable = findClickableParent(driver, element, 4);
                tapCenter(driver, clickable != null ? clickable : element);
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private String xpathLiteral(String value) {
        if (value == null) {
            return "''";
        }
        if (!value.contains("'")) {
            return "'" + value + "'";
        }
        if (!value.contains("\"")) {
            return "\"" + value + "\"";
        }

        String[] parts = value.split("'");
        StringBuilder builder = new StringBuilder("concat(");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                builder.append(",\"'\",");
            }
            builder.append("'").append(parts[i]).append("'");
        }
        builder.append(")");
        return builder.toString();
    }

    private String getStoredWorksCount(String accountName) {
        try {
            Account account = new Account();
            account.setDouyinId(accountName);
            List<Account> lists = accountService.selectAccountList(account);
            if (lists == null || lists.isEmpty()) {
                return "";
            }

            String json = lists.get(0).getJsonString();
            if (!StringUtils.isNotBlank(json)) {
                return "";
            }

            JSONObject obj = JSONObject.parseObject(json);
            String worksCount = obj.getString("works_count");
            return StringUtils.isNotBlank(worksCount) ? worksCount : "";
        } catch (Exception e) {
            logger.warning("读取已保存作品数失败: " + e.getMessage());
            return "";
        }
    }

    private Map<String, Object> buildComprehensiveVideoAccountInfo(String accountName, String worksCount) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", accountName);
        result.put("nickname", accountName);
        result.put("search_keyword", accountName);
        result.put("type", "综合视频");
        result.put("works", "综合视频");
        result.put("works_count", worksCount);
        result.put("video_count", StringUtils.isNotBlank(worksCount) ? worksCount : "0");
        return result;
    }

    private int[] countSearchVideosUntilNoMore(AndroidDriver<MobileElement> driver) {
        Set<String> videoSigns = new LinkedHashSet<>();
        int swipeCount = 0;
        int sameCountTimes = 0;
        int maxSwipe = 100;

        while (swipeCount <= maxSwipe) {
            int before = videoSigns.size();
            collectVisibleSearchVideos(driver, videoSigns);

            if (hasNoMoreSearchVideos(driver)) {
                logger.info("综合视频列表已到底，统计数量: " + videoSigns.size());
                break;
            }

            if (videoSigns.size() == before) {
                sameCountTimes++;
            } else {
                sameCountTimes = 0;
            }

            if (sameCountTimes >= 5) {
                logger.warning("综合视频列表连续多次没有新增，停止统计，当前数量: " + videoSigns.size());
                break;
            }

            if (!swipeSearchResults(driver, true)) {
                break;
            }

            swipeCount++;
            sleepQuietly(900 + (long) (Math.random() * 600));
        }

        collectVisibleSearchVideos(driver, videoSigns);
        return new int[]{videoSigns.size(), swipeCount};
    }

    /**
     * 统计到底后把搜索结果列表滚回顶部：逆向下滑与上滑相同的次数即可。
     *
     * <p>原先的实现是"返回 → 重新搜索一次"，同一任务内连续两次搜索极易触发抖音
     * 的搜索风控（操作频繁）；这里改为纯滚动，不产生任何新的搜索请求。</p>
     */
    private void scrollSearchBackToTop(AndroidDriver<MobileElement> driver, int swipes) {
        int rounds = Math.min(Math.max(swipes, 1) + 1, 80);
        for (int i = 0; i < rounds; i++) {
            if (!swipeSearchResults(driver, false)) break;
            sleepQuietly(300 + (long) (Math.random() * 300));
        }
        logger.info("综合视频列表已回滚到顶部: 下滑 " + rounds + " 次");
        sleepQuietly(800);
    }

    private void collectVisibleSearchVideos(AndroidDriver<MobileElement> driver, Set<String> videoSigns) {
        try {
            Dimension size = driver.manage().window().getSize();
            List<MobileElement> cards = driver.findElements(By.xpath(
                    "//android.widget.LinearLayout[@resource-id='com.ss.android.ugc.aweme:id/c7f']"
            ));

            for (MobileElement card : cards) {
                if (!card.isDisplayed()) continue;

                Rectangle rect = card.getRect();
                if (rect.getY() < 320 || rect.getY() > size.getHeight() - 80) {
                    continue;
                }

                String sign = buildSearchVideoSign(card);
                if (StringUtils.isNotBlank(sign)) {
                    videoSigns.add(sign);
                }
            }
        } catch (Exception e) {
            logger.warning("collect search videos failed: " + e.getMessage());
        }
    }

    private String buildSearchVideoSign(MobileElement card) {
        StringBuilder sign = new StringBuilder();
        String[] xpaths = {
                ".//*[contains(@resource-id,'desc')]",
                ".//*[contains(@resource-id,'title')]",
                ".//android.widget.TextView"
        };

        for (String xpath : xpaths) {
            try {
                List<MobileElement> texts = card.findElements(By.xpath(xpath));
                for (MobileElement text : texts) {
                    String value = Optional.ofNullable(text.getText()).orElse("").trim();
                    if (StringUtils.isNotBlank(value) && sign.indexOf(value) < 0) {
                        sign.append(value).append("|");
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return sign.toString();
    }

    private boolean hasNoMoreSearchVideos(AndroidDriver<MobileElement> driver) {
        try {
            return !driver.findElements(By.xpath(
                    "//*[contains(@text,'暂时没有更多') or contains(@text,'没有更多') " +
                            "or contains(@content-desc,'暂时没有更多') or contains(@content-desc,'没有更多')]"
            )).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private boolean swipeSearchResults(AndroidDriver<MobileElement> driver, boolean up) {
        try {
            Dimension size = driver.manage().window().getSize();
            int x = size.getWidth() / 2;
            int startY = up ? (int) (size.getHeight() * 0.78) : (int) (size.getHeight() * 0.35);
            int endY = up ? (int) (size.getHeight() * 0.35) : (int) (size.getHeight() * 0.78);

            new TouchAction<>(driver)
                    .press(PointOption.point(x, startY))
                    .waitAction(WaitOptions.waitOptions(Duration.ofMillis(350)))
                    .moveTo(PointOption.point(x, endY))
                    .release()
                    .perform();
            return true;
        } catch (Exception e) {
            logger.warning("swipe search results failed: " + e.getMessage());
            return false;
        }
    }

    private boolean swipeLeftToNearbyVideoFeed(AndroidDriver<MobileElement> driver) {
        try {
            Dimension size = driver.manage().window().getSize();
            int y = size.getHeight() / 2;
            int startX = (int) (size.getWidth() * 0.18);
            int endX = (int) (size.getWidth() * 0.82);

            new TouchAction<>(driver)
                    .press(PointOption.point(startX, y))
                    .waitAction(WaitOptions.waitOptions(Duration.ofMillis(450)))
                    .moveTo(PointOption.point(endX, y))
                    .release()
                    .perform();
            return true;
        } catch (Exception e) {
            logger.warning("swipe left failed: " + e.getMessage());
            return false;
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
        }
    }

    private boolean clickFirstSearchVideoIfPresent(AndroidDriver<MobileElement> driver) {
        String[] xpaths = {
                "//android.widget.LinearLayout[@resource-id='com.ss.android.ugc.aweme:id/c7f' and @clickable='true']",
                "//android.view.View[@resource-id='com.ss.android.ugc.aweme:id/p=1' and @clickable='true']",
                "//android.widget.ImageView[@resource-id='com.ss.android.ugc.aweme:id/cover']"
        };

        for (String xpath : xpaths) {
            try {
                List<MobileElement> elements = driver.findElements(By.xpath(xpath));
                for (MobileElement element : elements) {
                    if (!element.isDisplayed()) continue;

                    Rectangle rect = element.getRect();
                    if (rect.getY() < 320 || rect.getHeight() <= 0 || rect.getWidth() <= 0) {
                        continue;
                    }

                    MobileElement clickable = findClickableParent(driver, element, 3);
                    tapCenter(driver, clickable != null ? clickable : element);
                    logger.info("clicked first search video by xpath: " + xpath);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        return false;
    }

    private void tapCenter(AndroidDriver<MobileElement> driver, MobileElement el) {
        Rectangle r = el.getRect();
        int x = r.getX() + r.getWidth() / 2;
        int y = r.getY() + r.getHeight() / 2;

        new TouchAction<>(driver)
                .tap(PointOption.point(x, y))
                .perform();
    }

    private void tapPoint(AndroidDriver<MobileElement> driver, int x, int y) {
        new TouchAction<>(driver)
                .tap(PointOption.point(x, y))
                .perform();
    }
}
