package com.phone.adb;

import com.phone.module.service.DouyinTaskService;
import com.phone.module.service.IAccountContentService;
import com.phone.module.service.IAccountService;
import com.phone.module.service.IAddressAccountContentService;
import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.By;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.interactions.PointerInput;
import org.openqa.selenium.interactions.Sequence;
import org.openqa.selenium.remote.DesiredCapabilities;

import java.io.File;
import java.io.FileOutputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.logging.Logger;

public class DouyinCrawler {

    private static final Logger logger = Logger.getLogger(DouyinCrawler.class.getName());
    private AndroidDriver<MobileElement> driver;

    private final int screenWidth;
    private final int screenHeight;

    public final IAccountContentService accountContentService;
    public final IAddressAccountContentService addressAccountContentService;
    public final IAccountService accountService;

    private final DouyinTaskService douyinTaskService;
    public DouyinCrawler(AndroidDriver<MobileElement> driver,
                         IAccountContentService accountContentService,
                         IAddressAccountContentService addressAccountContentService,
                         IAccountService accountService,DouyinTaskService douyinTaskService) {
        this.driver = driver;
        this.screenWidth = driver.manage().window().getSize().width;
        this.screenHeight = driver.manage().window().getSize().height;
        this.accountContentService = accountContentService;
        this.addressAccountContentService = addressAccountContentService;
        this.accountService = accountService;
        this.douyinTaskService = douyinTaskService;
    }

    // ===========================
    // 启动抖音
    // ===========================
    public boolean startDouyin() {
        return DouyinApp.openHome(driver);
    }

    // ===========================
    // 搜索账号并进入主页
    // ===========================
    public boolean searchAndEnterAccount(String accountName) {
        logger.info("开始搜索账号: " + accountName);

        if (!isDeviceConnected()) return false;
        // 抖音对连续搜索有风控：间隔不足会直接提示"操作频繁"，这里统一排队。
        SearchGuard.beforeSearch("账号 " + accountName);
        // 抖音在模拟器上偶发 ANR 冻结 UI（"应用没有响应"弹窗），每步前检测恢复
        AnrGuard.recover(driver);
        if (!clickSearchButton()) return false;
        if (!inputSearchText(accountName)) return false;
        AnrGuard.recover(driver);
        if (!clickSearchSubmit()) return false;
        SearchGuard.recordSearch("账号 " + accountName);
        SearchGuard.settle(1500, 1500);
        SearchGuard.detectBlocked(driver, "账号 " + accountName);
        // 搜索结果页是重页面，抖音在这台模拟器上会直接崩（系统弹"屡次停止运行"）。
        // 崩溃后所有节点都被对话框顶掉，必须先判定，否则会一路误报成"搜不到账号"。
        DouyinAppCrashedException.check(driver, "搜索提交后");
        // 新版/720x1600：数字ID精确搜索会直接跳到用户主页、部分入口没有"用户"分类Tab，
        // 因此 Tab 未命中不再直接判失败：先校验当前页是否已是目标主页，再退回点击首个用户结果。
        boolean userTabClicked = selectUserTab();
        AnrGuard.recover(driver);
        DouyinLoginRequiredException.checkSearchResults(driver);
        // 搜索结果页若出现"操作频繁/安全验证"，立即停止本轮，避免升级为账号级限制。
        SearchGuard.detectBlocked(driver, "账号 " + accountName);
        DouyinApp.ensureSearchNetwork(driver);
        if (!userTabClicked) {
            logger.info("未找到用户分类Tab，先校验当前页是否已直达主页");
            if (verifyProfilePage()) {
                logger.info("当前页已是目标主页（搜索直达），跳过用户Tab");
                SearchGuard.markSearchSucceeded();
                return true;
            }
        }
        if (!clickFirstUser(accountName)) return false;
        boolean entered = verifyProfilePage();
        if (entered) SearchGuard.markSearchSucceeded();
        return entered;
    }

    // ===========================
    // 核心 UI 操作封装
    // ===========================
    private boolean isDeviceConnected() {
        try {
            driver.getPageSource();
            return true;
        } catch (Exception e) {
            logger.severe("设备未连接: " + e.getMessage());
            return false;
        }
    }

    private void clickByCoordinates(int x, int y) {
        PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger");
        Sequence tap = new Sequence(finger, 1);
        tap.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(), x, y));
        tap.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
        tap.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
        driver.perform(Arrays.asList(tap));
    }

    private boolean clickSearchButton() {
        // ✅ 新版40.9.0适配：desc 带后缀（"搜索，[unsupported type]"），精确匹配失效；
        //    与 DouyinAddressCrawler.SEARCH_CONTROL 对齐：模糊 contains + 限定抖音包名（避免误点桌面搜索）
        String[] searchButtonXpaths = {
                "//*[@clickable='true' and @package='com.ss.android.ugc.aweme' and not(self::android.widget.EditText)"
                        + " and (contains(@text,'搜索') or contains(@content-desc,'搜索'))]",
                "//*[@content-desc='搜索' and @clickable='true']",
                "//android.widget.ImageView[contains(@resource-id, 'search')]"
        };
        for (String xp : searchButtonXpaths) {
            if (clickIfExists(xp)) return true;
        }
        clickByCoordinates((int) (screenWidth * 0.9), (int) (screenHeight * 0.05));
        sleep(2000);
        return true;
    }

    private boolean inputSearchText(String accountName) {
        // 等待搜索页加载，EditText 是通用语义控件，新旧版均可命中。
        // 关键点：搜索框常常预填着上一次的关键词，只调 clear() 在未聚焦时不生效，
        // sendKeys 会把新词追加到旧词后面（例如 "92271799445" + "92271799445"），
        // 搜出来的就是完全不相关的账号。这里输入后必须校验内容，不一致就删字重输。
        for (int attempt = 0; attempt < 3; attempt++) {
            // 通知面板被拉下时会抢走窗口焦点，后面的点击和输入全部落在面板上，
            // Appium 直接报 "Unable to perform W3C actions"（2026-12-03 实际踩到）。
            AnrGuard.collapseNotificationShade(driver);
            try {
                Thread.sleep(2500);
            } catch (Exception ignored) {
            }
            String[] inputXpaths = {
                    "//*[@package='com.ss.android.ugc.aweme' and contains(@resource-id, 'search_edit_text')]",
                    "//android.widget.EditText"
            };
            for (String xp : inputXpaths) {
                try {
                    List<MobileElement> elements = driver.findElementsByXPath(xp);
                    if (elements.isEmpty()) continue;
                    MobileElement field = elements.get(0);
                    // 先点一下让输入框获得焦点，clear() 才会真正清空内容。
                    try {
                        field.click();
                        sleep(300);
                    } catch (Exception ignored) {
                    }
                    field.clear();
                    sleep(200);
                    if (!isEmptyField(field)) {
                        clearByBackspace(field, 32);
                    }
                    field.sendKeys(accountName);
                    sleep(400);
                    String actual = safeFieldText(field);
                    if (actual != null && actual.trim().equals(accountName.trim())) {
                        logger.info("搜索框输入校验通过: " + accountName);
                        return true;
                    }
                    logger.warning("搜索框内容与目标不一致，重试。期望=" + accountName + " 实际=" + actual);
                    clearByBackspace(field, 32);
                } catch (Exception e) {
                    logger.fine("输入搜索词失败: " + e.getMessage());
                    // 搜索页在模拟器上偶发 ANR（主线程卡死 39 秒以上），此时 Appium 的输入动作会抛
                    // "Unable to perform W3C actions"。继续重试只会在冻结界面上盲点，不如点掉"等待"后
                    // 干净地结束本轮，交给上层按设备故障降频重试。
                    if (AnrGuard.recover(driver)) {
                        throw new DouyinNotReadyException(
                                "搜索页无响应（ANR），已点击等待并中止本轮 device=" + driver.getCapabilities().getCapability("udid"), e);
                    }
                }
            }
            // 重新点一次搜索入口（可能停留在首页而非搜索页）
            if (attempt == 0) {
                logger.warning("搜索输入框未找到，尝试重新点击搜索入口");
                clickSearchButton();
            }
        }
        logger.severe("搜索输入框未就绪或内容始终不一致: " + accountName);
        return false;
    }

    private boolean isEmptyField(MobileElement field) {
        String text = safeFieldText(field);
        return text == null || text.trim().isEmpty();
    }

    private String safeFieldText(MobileElement field) {
        try {
            return field.getText();
        } catch (Exception e) {
            return null;
        }
    }

    /** 逐字删除：clear() 失效时的兜底（部分抖音版本忽略了 Appium 的 clear 指令）。 */
    private void clearByBackspace(MobileElement field, int maxChars) {
        try {
            field.click();
            for (int i = 0; i < maxChars; i++) {
                driver.pressKey(new io.appium.java_client.android.nativekey.KeyEvent(
                        io.appium.java_client.android.nativekey.AndroidKey.DEL));
            }
            sleep(200);
        } catch (Exception e) {
            logger.fine("退格清空搜索框失败: " + e.getMessage());
        }
    }

    /**
     * 点搜索按钮提交关键词。
     *
     * <p>2026-12-07 实测：输入框内容校验通过，页面却一直停在搜索联想列表（顶部有词、
     * 下面是"历史/猜你想搜"），后续 clickFirstUser 找不到用户卡片，被误报成
     * "搜索结果未识别到目标抖音号"。原因是点击没落到"搜索"按钮上。
     * 这里提交后必须校验是否真的离开了联想页，没离开就用回车键强制提交。</p>
     */
    private boolean clickSearchSubmit() {
        for (int attempt = 1; attempt <= 2; attempt++) {
            boolean clicked = clickIfExists("//*[@text='搜索' and not(@class='android.widget.EditText')]")
                    || clickIfExists("//*[@content-desc='搜索' and @clickable='true']");
            if (!clicked) {
                try {
                    driver.findElement(By.id("com.ss.android.ugc.aweme:id/3i9")).click();
                    clicked = true;
                } catch (Exception ignored) {
                    try {
                        driver.findElement(By.xpath("//android.widget.TextView[@content-desc='搜索']")).click();
                        clicked = true;
                    } catch (Exception ignoredToo) {
                        // 交给坐标兜底
                    }
                }
            }
            if (!clicked) {
                // 720x1600：搜索按钮固定在右上角，比例坐标比写死像素抗分辨率变化。
                org.openqa.selenium.Dimension size = driver.manage().window().getSize();
                clickByCoordinates((int) (size.width * 0.90), (int) (size.height * 0.06));
            }
            sleep(1500);
            if (!isSearchSuggestionPage()) return true;

            logger.info("仍停留在搜索联想页（第 " + attempt + " 次尝试），改用回车键提交");
            try {
                driver.pressKey(new io.appium.java_client.android.nativekey.KeyEvent(
                        io.appium.java_client.android.nativekey.AndroidKey.ENTER));
            } catch (Exception e) {
                logger.fine("回车提交失败: " + e.getMessage());
            }
            sleep(1500);
            if (!isSearchSuggestionPage()) return true;
        }
        logger.warning("搜索提交后仍停留在联想页，交给后续流程校验");
        return true;
    }

    /**
     * 是否停在"搜索联想页"（关键词已输入但没真正发起搜索）。
     *
     * <p>联想页特征：有"反馈"入口，且没有结果页的"综合/用户"分类 Tab、也没有抖音号信息。
     * 直接跳到用户主页的情况会带"抖音号"，所以不会被误判成联想页。</p>
     */
    private boolean isSearchSuggestionPage() {
        try {
            String src = driver.getPageSource();
            boolean hasFeedback = src.contains("反馈");
            boolean hasResultHint = src.contains("综合") || src.contains("用户") || src.contains("抖音号");
            return hasFeedback && !hasResultHint;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean selectUserTab() {
        try {
            Thread.sleep(2000);
        } catch (Exception e) {

        }
        // 720x1600：搜索结果页加载重，ANR 弹窗可能在此刻出现并吃掉全部节点，先恢复再查找
        AnrGuard.recover(driver);
        String[] tabXpaths = {
                "//*[@text='用户' or @content-desc='用户']",
                "//*[contains(@resource-id, 'tab_user')]",
        };
        for (String xp : tabXpaths) {
            if (clickIfExists(xp)) {
                sleep(2000);
                return true;
            }
        }
        // 一次未命中：可能 ANR 弹窗刚弹出，恢复后重试一轮再判失败
        if (AnrGuard.recover(driver)) {
            for (String xp : tabXpaths) {
                if (clickIfExists(xp)) {
                    sleep(2000);
                    return true;
                }
            }
        }
        logger.warning("用户分类Tab未找到");
        return false;
    }

    private boolean clickFirstUser(String accountName) {
        // Search ranking and display density change; never assume (250,520) is the target user.
        for (MobileElement element : driver.findElements(By.xpath(
                "//*[contains(@text,'抖音号') or contains(@content-desc,'抖音号')]"))) {
            String text = element.getText();
            if (text == null || !text.contains("抖音号")) text = element.getAttribute("content-desc");
            if (matchesSearchAccount(text, accountName)) {
                element.click();
                sleep(3000);
                if (profileHasExpectedId(driver.getPageSource(), accountName)) return true;
                driver.navigate().back();
                sleep(1000);
                break;
            }
        }
        // 40.3 renders names/IDs on canvas: only the avatar and follow button remain in XML.
        // Open a bounded set of avatar cards, then verify the actual profile ID before storing anything.
        for (int attempt = 0; attempt < 8 && searchResultAvatars().isEmpty(); attempt++) {
            sleep(500);
        }
        for (int index = 0; index < 8; index++) {
            // ANR 弹窗会吃掉搜索结果节点，逐轮恢复
            AnrGuard.recover(driver);
            List<MobileElement> avatars = searchResultAvatars();
            if (index >= avatars.size()) break;
            org.openqa.selenium.Rectangle bounds = avatars.get(index).getRect();
            if (!isSearchAvatar(bounds, screenWidth, screenHeight)) continue;
            clickByCoordinates(bounds.getX() + bounds.getWidth() / 2, bounds.getY() + bounds.getHeight() / 2);
            for (int wait = 0; wait < 16; wait++) {
                sleep(500);
                if (profileHasExpectedId(driver.getPageSource(), accountName)) return true;
                // 720x1600 软渲染慢：骨架页（粉丝已出、作品区未渲染）时轻滑一次触发懒加载。
                // 幅度从 0.17 屏压到 0.10 屏：原来这一滑会把主页头部整块推出屏幕，导致"抖音号"
                // 节点消失，后面又得下拉回顶，而那正好触发抖音的下拉刷新。
                if (wait == 8) {
                    try {
                        PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger");
                        Sequence swipe = new Sequence(finger, 1);
                        swipe.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(), screenWidth / 2, (int) (screenHeight * 0.70)));
                        swipe.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
                        swipe.addAction(finger.createPointerMove(Duration.ofMillis(300), PointerInput.Origin.viewport(), screenWidth / 2, (int) (screenHeight * 0.60)));
                        swipe.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
                        driver.perform(Arrays.asList(swipe));
                    } catch (Exception ignored) {
                    }
                }
            }
            String page = driver.getPageSource();
            // 半加载骨架页（粉丝/获赞已出但没有作品区和抖音号）再宽限一轮，避免误判
            if (page.contains("粉丝") && !page.contains("作品")) {
                logger.info("候选主页骨架页加载中，追加等待一轮: " + accountName);
                for (int extra = 0; extra < 10; extra++) {
                    sleep(1000);
                    page = driver.getPageSource();
                    if (profileHasExpectedId(page, accountName)) return true;
                    if (page.contains("作品")) break;
                }
            }
            // 上面 wait==8 的轻滑把主页头部推出屏幕后，"抖音号"节点会从层级里消失，
            // 于是这里会误判成"不是可验证主页"而整轮放弃。先把主页滚回顶部再看一次。
            if (!page.contains("抖音号") && page.contains("作品")) {
                if (profileHeaderVisible(page)) {
                    // 头部还在屏幕内（纯数字 UID 的账号主页本来就不展示"抖音号"），
                    // 这时页面已经在顶部，再往下拖只会触发抖音的下拉刷新，白白重载一遍。
                    logger.info("主页头部可见但没有抖音号（该号可能不展示），跳过回顶以免触发下拉刷新: "
                            + accountName);
                } else {
                    scrollProfileToTop();
                    page = driver.getPageSource();
                    if (profileHasExpectedId(page, accountName)) return true;
                }
            }
            if (!page.contains("抖音号") || !page.contains("作品")) {
                // 刚回顶（或刚被下拉刷新过）时页面可能还在重绘，再宽限一次，
                // 否则会把"正在加载"当成"不是用户主页"直接退出去，白丢一个候选。
                sleep(1500);
                page = driver.getPageSource();
                if (profileHasExpectedId(page, accountName)) return true;
            }
            if (!page.contains("抖音号") || !page.contains("作品")) {
                // 点开的未必是用户卡片：搜索结果里还混着"视频/直播/商品"卡片，
                // 点进去可能是个播放页或商品页，本来就没有"抖音号"。
                // 原来这里直接 return false 放弃整轮，等于第一个卡片没命中就再也不看后面，
                // 而 canvas 渲染下正好最需要多试几个——改成返回搜索页继续试下一个。
                logger.warning("候选卡片未进入可验证主页，尝试下一个: " + accountName);
                saveSearchDiag(accountName, page);
                // 只在"已经离开搜索页"时返回，否则 back 会把搜索页也退掉。
                boolean stillOnSearchPage = page.contains("综合") && page.contains("直播");
                if (!stillOnSearchPage) {
                    try {
                        driver.navigate().back();
                        sleep(1200);
                    } catch (Exception ignored) {
                    }
                }
                continue;
            }
            // 抖音号存在但不匹配：返回搜索结果继续看下一个候选，不能直接放弃。
            logger.info("候选主页抖音号不匹配，尝试下一个: " + accountName);
            driver.navigate().back();
            sleep(1000);
        }
        DouyinLoginRequiredException.checkSearchResults(driver);
        // 候选卡片都没能进主页时，也可能是抖音在翻页过程中崩了：先判定，别把崩溃当成"没搜到"
        DouyinAppCrashedException.check(driver, "搜索结果页");
        logger.warning("搜索结果未识别到目标抖音号: " + accountName);
        saveSearchDiag(accountName, driver.getPageSource());
        return false;
    }

    /**
     * 把主页滚回顶部：昵称/抖音号只有在头部可见时才出现在页面层级里。
     *
     * <p>只能在"头部确实被滑出屏幕"时调用。抖音个人主页本身就是下拉刷新容器，
     * 页面已经在顶部时再往下拖会被当成下拉刷新（顶部出现转圈、整页重新请求数据），
     * 既慢又会让刚拿到的层级失效，看起来就像"在别人主页下拉刷新一下然后退出"。
     * 所以这里把幅度从 0.45 屏压到 0.22 屏，并且只补一次。</p>
     */
    private void scrollProfileToTop() {
        for (int i = 0; i < 2; i++) {
            try {
                PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger");
                Sequence swipe = new Sequence(finger, 1);
                swipe.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(),
                        screenWidth / 2, (int) (screenHeight * 0.32)));
                swipe.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
                swipe.addAction(finger.createPointerMove(Duration.ofMillis(260), PointerInput.Origin.viewport(),
                        screenWidth / 2, (int) (screenHeight * 0.54)));
                swipe.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
                driver.perform(Arrays.asList(swipe));
                sleep(900);
                if (profileHeaderVisible(driver.getPageSource())) {
                    logger.info("主页头部已回到屏幕内，停止回顶");
                    return;
                }
            } catch (Exception e) {
                logger.fine("主页回滚顶部失败: " + e.getMessage());
                return;
            }
        }
        logger.info("主页已滚回顶部，重新校验抖音号");
    }

    /**
     * 主页头部（粉丝/获赞那一块）是否还在屏幕内。
     *
     * <p>头部被滑出屏幕后这些节点会从 XML 里消失。用它来区分"需要回顶"和
     * "本来就在顶部、只是这个账号不展示抖音号（纯数字 UID）"两种情况，
     * 后者绝不能再下拉，否则必然触发抖音的下拉刷新。</p>
     */
    private static boolean profileHeaderVisible(String source) {
        return source != null && source.contains("粉丝") && source.contains("作品");
    }

    /** 搜索结果页识别失败时留存源码，便于离线诊断新版 UI 结构（同 no_comment_entry 机制）。 */
    private void saveSearchDiag(String accountName, String page) {
        // 崩溃对话框也会被当成"搜索结果页"落盘，白白污染诊断目录（今天就有 3.6KB 的 aerr 弹窗）。
        if (DouyinAppCrashedException.looksLikeCrashDialog(page)) {
            logger.warning("当前是系统崩溃对话框，跳过搜索结果诊断留存: " + accountName);
            return;
        }
        try {
            String dir = DouyinPathUtils.resolve("videosDir");
            java.nio.file.Path diag = java.nio.file.Paths.get(dir, "no_search_user_"
                    + accountName.replaceAll("[^a-zA-Z0-9_-]", "_") + "_" + System.currentTimeMillis() + ".xml");
            java.nio.file.Files.writeString(diag, page == null ? "" : page);
            logger.warning("搜索结果页源码已留存: " + diag);
        } catch (Exception ignore) {
        }
    }

    static final String SEARCH_RESULT_AVATARS = "//*[@content-desc='关注按钮']/../*[not(@content-desc='关注按钮')][1]";

    /** 用户卡片容器：卡片里一定有"关注按钮"或"已关注按钮"。 */
    static final String SEARCH_RESULT_CARDS = "//*[contains(@content-desc,'关注按钮')]/..";

    /**
     * 搜索结果里可点击的用户头像。
     *
     * <p>旧实现只认 content-desc="关注按钮"，已关注的账号按钮文案是"已关注按钮"，
     * 于是整组候选为空，或退化成点"别的用户"的关注按钮兄弟节点——结果打开的是完全
     * 不相干的账号（例如搜 92271799445 却进了 90845949445 的主页）。
     * 这里按"卡片内左侧方形头像"定位，已关注/未关注都适用。</p>
     */
    private List<MobileElement> searchResultAvatars() {
        List<MobileElement> avatars = new ArrayList<>();
        try {
            for (MobileElement card : driver.findElements(By.xpath(SEARCH_RESULT_CARDS))) {
                for (MobileElement element : card.findElements(By.xpath(".//*"))) {
                    try {
                        if (!element.isDisplayed()) continue;
                        org.openqa.selenium.Rectangle bounds = element.getRect();
                        if (!isSearchAvatar(bounds, screenWidth, screenHeight)) continue;
                        avatars.add(element);
                        break;
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            logger.fine("解析搜索结果头像失败: " + e.getMessage());
        }
        if (avatars.isEmpty()) {
            // 兜底：老的精确匹配（部分版本卡片结构没变）。
            avatars.addAll(driver.findElements(By.xpath(SEARCH_RESULT_AVATARS)));
        }
        return avatars;
    }

    static boolean isSearchAvatar(org.openqa.selenium.Rectangle bounds, int width, int height) {
        return bounds.getX() >= 0 && bounds.getX() < width / 2 && bounds.getY() > height / 10
                && bounds.getWidth() >= 40 && bounds.getWidth() <= width / 3
                && bounds.getHeight() >= 40 && bounds.getHeight() <= height / 5
                && bounds.getY() + bounds.getHeight() <= height;
    }

    static boolean profileHasExpectedId(String source, String accountName) {
        if (source == null) return false;
        if (!source.contains("粉丝") || !source.contains("作品")) return false;
        if (matchesSearchAccount(source, accountName)) return true;
        // 纯数字 UID（如 1871138163）：抖音主页不展示"抖音号：xxx"文本，搜索 UID 时
        // 首个用户卡片即目标；主页骨架成立（粉丝+作品+封面层 qbb）且页面无抖音号时接受。
        boolean numericId = accountName != null && accountName.matches("\\d{6,}");
        return numericId && !source.contains("抖音号") && source.contains("qbb");
    }

    static boolean matchesSearchAccount(String label, String accountName) {
        if (label == null || accountName == null) return false;
        java.util.regex.Matcher match = java.util.regex.Pattern.compile("抖音号\\s*[:：]?\\s*([A-Za-z0-9_.-]+)").matcher(label);
        return match.find() && accountName.equalsIgnoreCase(match.group(1));
    }

    private boolean verifyProfilePage() {
        for (int attempt = 0; attempt < 6; attempt++) {
            AnrGuard.recover(driver);
            String source = driver.getPageSource();
            if (source.contains("抖音号") && source.contains("粉丝") && source.contains("作品")) return true;
            // 纯数字 UID 主页无"抖音号"文本：作品网格封面层 qbb 是主页独有强特征，
            // 与粉丝/作品标签同时成立即判定已进入主页（搜索页不含 qbb）。
            if (source.contains("粉丝") && source.contains("作品") && source.contains("qbb")) {
                logger.info("主页验证通过（无抖音号文本，按作品网格骨架判定）");
                return true;
            }
            // 720x1600 软渲染较慢：主页骨架已出（粉丝/获赞）但作品区/抖音号未渲染时，
            // 轻微上滑一次触发懒加载，继续等待，避免半加载页误判失败。
            if (attempt == 2 && source.contains("粉丝") && !source.contains("作品")) {
                try {
                    int w = driver.manage().window().getSize().width;
                    int h = driver.manage().window().getSize().height;
                    PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger");
                    Sequence swipe = new Sequence(finger, 1);
                    swipe.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(), w / 2, (int) (h * 0.75)));
                    swipe.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()));
                    swipe.addAction(finger.createPointerMove(Duration.ofMillis(300), PointerInput.Origin.viewport(), w / 2, (int) (h * 0.58)));
                    swipe.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
                    driver.perform(Arrays.asList(swipe));
                    logger.info("主页骨架已渲染但作品区缺失，轻滑触发懒加载");
                } catch (Exception ignored) {
                }
            }
            sleep(1000);
        }
        logger.warning("未能验证进入主页");
        return false;
    }

    private boolean clickIfExists(String xpath) {
        try {
            List<MobileElement> elements = driver.findElementsByXPath(xpath);
            if (!elements.isEmpty()) {
                elements.get(0).click();
                sleep(1500);
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("人员采集已取消", e);
        }
    }

    // ===========================
    // 获取账号信息
    // ===========================
    public Map<String, Object> fetchAccountInfo(String type ,String status,String devId,String douyinId) {
        AccountInfoFetcher fetcher = new AccountInfoFetcher(driver, DouyinPathUtils.root()
                , accountContentService,
                addressAccountContentService,
                accountService,douyinTaskService);
        Map<String, Object> info = fetcher.getAccountBasicInfo(type,status,devId,douyinId);

        System.out.println("========== 抖音主页解析结果 ==========");
        info.forEach((k, v) -> System.out.println(k + " : " + v));
        System.out.println("===================================");

        return info;
    }

//    public void quit() {
//        if (driver != null) driver.quit();
//    }

//    // ===========================
//    // 静态入口：爬取账号信息
//    // ===========================
//    public static Map<String, Object> crawlAccount(String devId, String accountName) {
//        Map<String, Object> info = new HashMap<>();
//        AndroidDriver<MobileElement> driver = null;
//
//        try {
//            DesiredCapabilities capabilities = new DesiredCapabilities();
//            capabilities.setCapability("platformName", "Android");
//            capabilities.setCapability("deviceName", "Android Device");
//            capabilities.setCapability("udid", devId);
//            capabilities.setCapability("appPackage", "com.ss.android.ugc.aweme");
//            capabilities.setCapability("appActivity", ".main.MainActivity");
//            capabilities.setCapability("noReset", true);
//
//            driver = new AndroidDriver<>(new URL("http://127.0.0.1:4723/wd/hub"), capabilities);
//
//            DouyinCrawler crawler = new DouyinCrawler(driver,
//
//                    accountContentService,
//                    addressAccountContentService,
//                    accountService);
//
//            if (!crawler.startDouyin()) return info;
//            if (!crawler.searchAndEnterAccount(accountName)) return info;
//
//            info = crawler.fetchAccountInfo();
//            return info;
//
//        } catch (MalformedURLException e) {
//            e.printStackTrace();
//            return info;
//        } finally {
//            if (driver != null) driver.quit();
//        }
//    }

//    public static void main(String[] args) {
//        String devId = "emulator-5668";
//        String accountName = "Becarefulleea";
//
//        Map<String,Object> info = crawlAccount(devId, accountName);
//        System.out.println(info);
//    }
//
//    public static void main(String[] args) {
//        String devId = "emulator-5668";
//
//        // 想抓多个账号，填在这里
//        String[] accountNames = new String[]{
//                "40691348894",
//                "EQLQ",
//                "37912855169",
//                "chunbuwanyes"
//        };
//
//        AndroidDriver<MobileElement> driver = null;
//
//        try {
//            DesiredCapabilities caps = new DesiredCapabilities();
//            caps.setCapability("platformName", "Android");
//            caps.setCapability("deviceName", "Android Device");
//            caps.setCapability("udid", devId);
//            caps.setCapability("appPackage", "com.ss.android.ugc.aweme");
//            caps.setCapability("appActivity", ".main.MainActivity");
//            caps.setCapability("noReset", true);
//            caps.setCapability("automationName", "UiAutomator2"); // 必填
//
//            driver = new AndroidDriver<>(new URL("http://127.0.0.1:4723/wd/hub"), caps);
//
//            DouyinCrawler crawler = new DouyinCrawler(driver);
//
//            if (!crawler.startDouyin()) return;
//
//            for (String accountName : accountNames) {
//
//                System.out.println("\n==============================");
//                System.out.println("开始处理账号: " + accountName);
//                System.out.println("==============================");
//
//                if (!crawler.searchAndEnterAccount(accountName)) {
//                    System.out.println("❌ 无法进入账号: " + accountName + "，跳过");
//                    continue;
//                }
//
//                AccountInfoFetcherVoid fetcher = new AccountInfoFetcherVoid(driver);
//
//                // 开始录屏
//                System.out.println("开始录屏...");
//                driver.startRecordingScreen();
//
//                List<Map<String, Object>> allVideos = fetcher.recordAllVideosAndComments(devId, accountName);
//
//                // 你需要的话也可以打印
//                // allVideos.forEach(System.out::println);
//
//                System.out.println("⭐ 账号完成: " + accountName);
//            }
//
//        } catch (Exception e) {
//            e.printStackTrace();
//        } finally {
//            if (driver != null) driver.quit();
//        }
//    }


}
