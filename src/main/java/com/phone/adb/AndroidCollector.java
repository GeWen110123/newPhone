package com.phone.adb;

import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.remote.DesiredCapabilities;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 采集端连接中枢：ADB 与 Appium 会话共用同一服务端口。
 * 目标为雷电模拟器实例（见 {@link EmulatorRuntime}），不再连接真机 ADB。
 */
public final class AndroidCollector {
    /** 雷电 9（Android 9）默认安装目录，其根目录自带 adb.exe；可用 LDPLAYER_HOME 覆盖。 */
    private static final List<String> LDPLAYER_HOMES = List.of(
            "C:/leidian/LDPlayer9",
            "D:/leidian/LDPlayer9",
            "E:/leidian/LDPlayer9",
            "C:/LDPlayer/LDPlayer9",
            "D:/LDPlayer/LDPlayer9",
            "C:/Program Files/LDPlayer/LDPlayer9",
            "C:/Program Files (x86)/LDPlayer9");

    /**
     * Appium 默认地址：与 run-ldplayer.ps1 / application.yml 保持一致（4725），
     * 不能再各自写一套默认值，否则从 IDE 启动后端时会连到没人监听的端口。
     */
    private static final String DEFAULT_APPIUM_URL = "http://127.0.0.1:4725/wd/hub";

    private static final AndroidCollector INSTANCE = new AndroidCollector();
    private final List<String> adbCommand;

    /** 由 {@link EmulatorRuntime} 在启动时写入 Spring 解析后的地址，保证配置与代码同源。 */
    private static volatile String appiumUrlOverride;

    private AndroidCollector() {
        this.adbCommand = null;
    }

    AndroidCollector(List<String> adbCommand) {
        if (adbCommand.isEmpty()) throw new IllegalArgumentException("ADB command is required");
        this.adbCommand = List.copyOf(adbCommand);
    }

    public static AndroidCollector current() {
        return INSTANCE;
    }

    /** 注入 Spring 配置解析出的 Appium 地址（phone.emulator.appium-url / APPIUM_URL）。 */
    public static void setAppiumUrl(String url) {
        if (url != null && !url.isBlank()) appiumUrlOverride = url.trim();
    }

    /** Appium 地址解析顺序：Spring 配置 → 环境变量/系统属性 APPIUM_URL → 默认 4725。 */
    public static String appiumUrl() {
        String override = appiumUrlOverride;
        if (override != null) return override;
        return setting("APPIUM_URL", DEFAULT_APPIUM_URL);
    }

    public List<String> adbPrefix() {
        if (adbCommand != null) return adbCommand;
        int port = adbServerPort();
        return List.of(resolveAdbExecutable(), "-P", Integer.toString(port));
    }

    /**
     * 解析 adb 可执行文件的绝对路径。
     *
     * <p>直接依赖裸命令 {@code adb} 会在 IDE 启动（PATH 中无 platform-tools）时抛出
     * {@code CreateProcess error=2}，因此这里按「显式配置 → Android SDK → 雷电自带 →
     * PATH → 常见安装位置」的顺序查找，找不到时给出可操作的提示。</p>
     */
    static String resolveAdbExecutable() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        String name = windows ? "adb.exe" : "adb";
        List<String> searched = new ArrayList<>();

        String configured = setting("ADB_PATH", "");
        if (!configured.isEmpty()) {
            try {
                Path candidate = Path.of(configured);
                if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().normalize().toString();
            } catch (java.nio.file.InvalidPathException e) {
                // 落在下面的可读提示里。
            }
            searched.add(configured + "(ADB_PATH 指向的文件不存在)");
        }

        for (String directory : adbSearchDirectories(windows)) {
            Path candidate;
            try {
                candidate = Path.of(directory, name);
            } catch (java.nio.file.InvalidPathException e) {
                continue; // PATH 中可能存在非法字符的目录项，跳过即可。
            }
            if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().normalize().toString();
            searched.add(candidate.toString());
        }

        throw new IllegalStateException("找不到 adb 可执行文件，采集无法启动。"
                + "请设置环境变量 ADB_PATH 指向 adb.exe（本机可用 C:/leidian/LDPlayer9/adb.exe 或 "
                + "D:/D3SereinLab/sdk-win/platform-tools/adb.exe），"
                + "或设置 ANDROID_HOME，或直接用 ./run-ldplayer.ps1 -StartBackend 启动后端（会自动注入 ADB_PATH）。"
                + "已尝试: " + String.join("; ", searched));
    }

    /**
     * adb 候选目录：Android SDK → 雷电安装目录 → PATH。
     *
     * <p>优先 Android SDK（与 {@code run-ldplayer.ps1}、Appium 选用的 adb 保持一致），
     * 其次雷电自带 adb，最后才扫 PATH，避免依赖用户手工配置环境变量。</p>
     */
    private static List<String> adbSearchDirectories(boolean windows) {
        List<String> directories = new ArrayList<>();
        String sdk = setting("ANDROID_HOME", setting("ANDROID_SDK_ROOT", ""));
        if (!sdk.isEmpty()) directories.add(sdk + "/platform-tools");
        if (windows) {
            directories.add("C:/Android/sdk/platform-tools");
            directories.add("D:/D3SereinLab/sdk-win/platform-tools");
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                directories.add(localAppData + "/Android/Sdk/platform-tools");
            }
        }

        String ldHome = setting("LDPLAYER_HOME", "");
        if (!ldHome.isEmpty()) directories.add(ldHome);
        if (windows) directories.addAll(LDPLAYER_HOMES);

        String path = System.getenv("PATH");
        if (path != null) {
            for (String entry : path.split(java.io.File.pathSeparator)) {
                if (!entry.isBlank()) directories.add(entry);
            }
        }
        return directories;
    }

    public ProcessBuilder adb(String... arguments) {
        List<String> command = new ArrayList<>(adbPrefix());
        command.addAll(Arrays.asList(arguments));
        return new ProcessBuilder(command);
    }

    public boolean isOnline(String deviceId) throws IOException, InterruptedException {
        requireDevice(deviceId);
        if (hasDeviceState(deviceId)) return true;
        // 雷电/其他模拟器的 ADB 端口可能未被本地服务登记：emulator-5554 对应 127.0.0.1:5555，
        // 连上后再核对一次原设备号，避免把"连接成功"当成"设备可用"。
        String endpoint = tcpEndpoint(deviceId);
        if (endpoint == null) return false;
        Process reconnect = adb("connect", endpoint).redirectErrorStream(true).start();
        try {
            if (!reconnect.waitFor(10, TimeUnit.SECONDS)) {
                throw new IOException("ADB emulator reconnect timed out: " + deviceId);
            }
            reconnect.getInputStream().readAllBytes();
        } finally {
            if (reconnect.isAlive()) reconnect.destroyForcibly();
        }
        // Appium 会话只用任务登记的设备号，因此必须以该序列号本身的状态为准。
        return hasDeviceState(deviceId);
    }

    /**
     * 设备的 ADB 端点：{@code IP:PORT} 原样返回（局域网里的模拟器也一样），
     * {@code emulator-NNNN} 映射到本机 NNNN+1。
     */
    private static String tcpEndpoint(String deviceId) {
        String value = deviceId.trim();
        java.util.regex.Matcher tcp = java.util.regex.Pattern
                .compile("^((?:\\d{1,3}\\.){3}\\d{1,3}|localhost):(\\d{1,5})$").matcher(value);
        if (tcp.matches()) {
            int port = Integer.parseInt(tcp.group(2));
            return port >= 1 && port <= 65535 ? value : null;
        }
        java.util.regex.Matcher emulator = java.util.regex.Pattern
                .compile("^emulator-(\\d{3,5})$").matcher(value);
        if (!emulator.matches()) return null;
        int adbPort = Integer.parseInt(emulator.group(1)) + 1;
        return adbPort >= 1 && adbPort <= 65535 ? "127.0.0.1:" + adbPort : null;
    }

    private boolean hasDeviceState(String deviceId) throws IOException, InterruptedException {
        Process process = adb("-s", deviceId, "get-state").redirectErrorStream(true).start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IOException("ADB device status timed out: " + deviceId);
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.exitValue() == 0 && output.lines().anyMatch(line -> line.trim().equals("device"));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    void launchApp(String deviceId, String appPackage, boolean reset) throws IOException, InterruptedException {
        requireDevice(deviceId);
        if (!appPackage.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) {
            throw new IllegalArgumentException("无效的应用包名");
        }
        if (reset) adbShell(deviceId, "am", "force-stop", appPackage);
        IOException failure = null;
        for (String component : launchCandidates(deviceId, appPackage)) {
            String result = adbShell(deviceId, "am", "start", "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER", "-n", component);
            if (result.contains("Error") || result.contains("Exception")
                    || result.contains("Permission Denial") || result.contains("does not exist")) {
                failure = new IOException("应用启动请求失败(" + component + "): " + result.trim());
                continue;
            }
            return;
        }
        throw failure == null ? new IOException("未找到应用启动入口: " + appPackage) : failure;
    }

    /**
     * 结束应用进程。用于抖音卡在启动闪屏/主线程卡死时收尸：
     * 这种进程会一直占着无障碍根节点，Appium 的 findElements 只会持续超时。
     */
    void forceStop(String deviceId, String appPackage) throws IOException, InterruptedException {
        requireDevice(deviceId);
        if (!appPackage.matches("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) {
            throw new IllegalArgumentException("无效的应用包名");
        }
        adbShell(deviceId, "am", "force-stop", appPackage);
    }

    /**
     * 启动入口候选顺序：配置的 Activity → MainActivity → launcher 解析结果。
     *
     * <p>抖音的 SplashActivity 在雷电 ARM 兼容层（libhoudini）上播放启动广告视频时
     * 频繁触发 SIGSEGV（vod_st_man 线程），表现为"抖音屡次停止运行"后回到桌面；
     * 直接拉起 MainActivity 可跳过广告视频，实测稳定。若目标版本没有导出 MainActivity，
     * am start 会返回 Permission Denial，此时再回退到 launcher 解析结果。</p>
     */
    private List<String> launchCandidates(String deviceId, String appPackage) throws IOException, InterruptedException {
        List<String> candidates = new ArrayList<>();
        String configured = setting("DOUYIN_APP_ACTIVITY", ".main.MainActivity");
        if (!configured.isBlank()) {
            String component = configured.contains("/") ? configured
                    : appPackage + "/" + (configured.startsWith(".") ? configured : "." + configured);
            if (component.startsWith(appPackage + "/")) candidates.add(component);
        }
        String mainActivity = appPackage + "/.main.MainActivity";
        if (!candidates.contains(mainActivity)) candidates.add(mainActivity);
        try {
            String launcher = adbShell(deviceId, "cmd", "package", "resolve-activity", "--brief",
                    "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", appPackage)
                    .lines().map(String::trim)
                    .filter(line -> line.startsWith(appPackage + "/") && line.matches("[A-Za-z0-9_./$]+"))
                    .findFirst().orElse(null);
            if (launcher != null && !candidates.contains(launcher)) candidates.add(launcher);
        } catch (IOException ignored) {
            // 解析入口失败不影响前两个候选（MainActivity 通常已足够）。
        }
        return candidates;
    }

    private String adbShell(String deviceId, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("-s", deviceId, "shell"));
        command.addAll(Arrays.asList(arguments));
        Process process = adb(command.toArray(String[]::new)).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("ADB 应用命令超时: " + deviceId);
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException(output.trim());
            return output;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public AndroidDriver<MobileElement> connect(String deviceId) throws IOException, InterruptedException {
        if (!isOnline(deviceId)) throw new IOException("Device offline or unauthorized: " + deviceId);
        String appium = appiumUrl();
        awaitAppiumReady(appium);
        DesiredCapabilities caps = capabilities(deviceId);
        AndroidDriver<MobileElement> driver = new AndroidDriver<>(new URL(appium), caps);
        try {
            // Video animations never become idle; explicit page checks handle readiness.
            driver.setSetting("waitForIdleTimeout", 0);
            return driver;
        } catch (RuntimeException e) {
            try { driver.quit(); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    /**
     * 建会话前先确认 Appium 在监听且能正常应答。
     *
     * <p>不探测时，Selenium 只会抛出裸的 {@code Connection refused: getsockopt}，
     * 从堆栈上区分不出「Appium 没启动」「端口写错」和「进程假死」这三种情况；
     * 探测失败属于确定性的配置问题，调用方也就不应该再做无意义的重试。</p>
     */
    private static void requireAppiumReady(String appiumUrl) throws IOException {
        URL statusUrl;
        try {
            statusUrl = new URL(appiumUrl.endsWith("/") ? appiumUrl + "status" : appiumUrl + "/status");
        } catch (java.net.MalformedURLException e) {
            throw new IOException("APPIUM_URL 不是合法地址: " + appiumUrl, e);
        }
        java.net.HttpURLConnection connection = (java.net.HttpURLConnection) statusUrl.openConnection();
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("GET");
        int code;
        try {
            code = connection.getResponseCode();
        } catch (IOException e) {
            throw new AppiumUnreachableException("Appium 不可用: " + appiumUrl + "（" + e.getMessage() + "）。"
                    + "请先运行 ./start-crawl.ps1 启动 Appium 1.22.3（默认端口 4725 不变），"
                    + "并确认后端进程的 APPIUM_URL 与该端口一致。", e);
        } finally {
            connection.disconnect();
        }
        if (code < 200 || code >= 300) {
            throw new IOException("Appium 应答异常(HTTP " + code + "): " + appiumUrl
                    + "，请检查 Appium 日志后重启。");
        }
    }

    /**
     * 等待 Appium 恢复，而不是一发现连不上就把任务判失败。
     *
     * <p>Appium 1.22.3 遇到会话清理阶段的 adb 超时会抛 uncaughtException，整个进程退出；
     * 守护进程（scripts/watchdog.ps1）通常 20 秒内会把它重新拉起。若这里立刻抛错，
     * 每崩溃一次就会白白失败一个任务，还会被计入设备熔断。给一个等待窗口就能把
     * 「Appium 重启」这段空窗期平滑过渡掉。</p>
     *
     * <p>只对「连不上」重试；HTTP 应答异常（配置错误、端口被别的服务占着）立刻失败，
     * 那种情况等多久都不会好。</p>
     */
    private static void awaitAppiumReady(String appiumUrl) throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + appiumReadyWaitSeconds() * 1000L;
        while (true) {
            try {
                requireAppiumReady(appiumUrl);
                return;
            } catch (AppiumUnreachableException e) {
                if (System.currentTimeMillis() >= deadline) throw e;
                TimeUnit.SECONDS.sleep(3);
            }
        }
    }

    /** 等待 Appium 恢复的窗口秒数（Appium 重启一般 10-30 秒）。 */
    private static long appiumReadyWaitSeconds() {
        try {
            return Math.max(0L, Long.parseLong(setting("APPIUM_READY_WAIT_SECONDS", "45")));
        } catch (NumberFormatException e) {
            return 45L;
        }
    }

    /** 「连不上 Appium」的专用异常：这类失败可以等守护进程把 Appium 拉回来。 */
    private static final class AppiumUnreachableException extends IOException {
        private static final long serialVersionUID = 1L;

        AppiumUnreachableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    DesiredCapabilities capabilities(String deviceId) {
        requireDevice(deviceId);
        DesiredCapabilities caps = new DesiredCapabilities();
        caps.setCapability("platformName", "Android");
        caps.setCapability("automationName", "UiAutomator2");
        caps.setCapability("deviceName", deviceId);
        caps.setCapability("udid", deviceId);
        // 包名按设备取：雷电是抖音、蓝叠是 TikTok，不能把同一台设备的包名下发给另一台。
        caps.setCapability("appPackage", DeviceProfiles.appPackage(deviceId));
        caps.setCapability("appActivity", setting("DOUYIN_APP_ACTIVITY", ".main.MainActivity"));
        caps.setCapability("noReset", true);
        caps.setCapability("autoLaunch", false);
        caps.setCapability("dontStopAppOnReset", true);
        caps.setCapability("newCommandTimeout", 300);
        caps.setCapability("adbExecTimeout", 60000);
        caps.setCapability("uiautomator2ServerLaunchTimeout", 60000);
        int port = adbServerPort();
        caps.setCapability("adbPort", port);
        // 非默认端口通常由模拟器自带 ADB 服务占用，Appium 不得重建它。
        if (port != 5037) caps.setCapability("suppressKillServer", true);
        return caps;
    }

    private static int adbServerPort() {
        String value = setting("ADB_SERVER_PORT", "5037");
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65535) return port;
        } catch (NumberFormatException ignored) {
            // Report the configuration name instead of a later device-offline error.
        }
        throw new IllegalArgumentException("ADB_SERVER_PORT must be an integer between 1 and 65535");
    }

    private static void requireDevice(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) throw new IllegalArgumentException("Device ID is required");
    }

    public static String setting(String name, String fallback) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
