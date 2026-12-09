package com.phone.adb;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 采集端模拟器运行时（雷电模拟器 9）。
 *
 * <p>项目原先绑定 D3 模板实例，现改为雷电模拟器：用 {@code ldconsole.exe} 启停/查询实例，
 * ADB 走雷电本地端口（默认 5555，对应序列号 {@code emulator-5554}），Appium 使用同一
 * ADB 服务端口，不再需要兼容层与一键部署回执。</p>
 *
 * <p>启动入口为 {@code run-ldplayer.ps1}，它负责启动雷电实例、检查 ADB、启动 Appium
 * 并把环境变量传给后端进程。</p>
 */
@Component
public class EmulatorRuntime {
    /** 雷电 9 默认安装目录；可用 LDPLAYER_HOME 覆盖。 */
    private static final List<String> DEFAULT_HOMES = List.of(
            "C:/leidian/LDPlayer9",
            "D:/leidian/LDPlayer9",
            "E:/leidian/LDPlayer9",
            "C:/LDPlayer/LDPlayer9",
            "D:/LDPlayer/LDPlayer9",
            "C:/Program Files/LDPlayer/LDPlayer9",
            "C:/Program Files (x86)/LDPlayer9");

    @Value("${phone.emulator.enabled:true}")
    private boolean enabled;
    @Value("${phone.emulator.instance-name:}")
    private String instanceName;
    @Value("${phone.emulator.instance-index:0}")
    private int instanceIndex;
    @Value("${phone.emulator.serial:emulator-5554}")
    private String configuredSerial;
    @Value("${phone.emulator.adb-server-port:5037}")
    private int configuredAdbPort;
    @Value("${phone.emulator.appium-url:http://127.0.0.1:4725/wd/hub}")
    private String appiumUrl;
    @Value("${phone.emulator.home:}")
    private String configuredHome;
    @Value("${phone.emulator.start-script:run-ldplayer.ps1}")
    private String startScript;
    @Value("${phone.emulator.auto-start:false}")
    private boolean autoStart;

    /**
     * 把 Spring 解析出的 Appium 地址同步给 {@link AndroidCollector}。
     *
     * <p>采集链路用的是静态单例 AndroidCollector，拿不到 Spring 配置；不同步时它只能读
     * 环境变量，从 IDE 启动（没有 APPIUM_URL）就会回落到硬编码端口，与这里显示的地址不一致。</p>
     */
    @PostConstruct
    void shareAppiumUrl() {
        AndroidCollector.setAppiumUrl(appiumUrl);
    }

    /** 面向前端的模拟器状态快照。字段名与旧 D3 接口保持一致，避免前端改版。 */
    public record Status(
            boolean enabled,
            String instanceName,
            String serial,
            int adbServerPort,
            String appiumUrl,
            boolean online,
            boolean runtimeReady,
            boolean appLaunchVerified,
            boolean calibrationReady,
            String startupManifest,
            String deploymentManifest,
            String calibrationPath,
            String message) {
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isAutoStart() {
        return autoStart;
    }

    /**
     * 模拟器设备号：{@code emulator-NNNN} 或 {@code IP:PORT} 形式；真机码不会命中。
     *
     * <p>不仅限本机回环地址：蓝叠/雷电可以把 ADB 暴露到局域网（雷电默认监听 0.0.0.0:5555），
     * 局域网里的机器连上后序列号就是 {@code 192.168.x.x:5555} 这种形式，必须同样按模拟器对待。</p>
     */
    public static boolean isEmulatorSerial(String deviceId) {
        if (deviceId == null) return false;
        String value = deviceId.trim();
        return value.matches("emulator-\\d{3,5}")
                || value.matches("(?:\\d{1,3}\\.){3}\\d{1,3}:\\d{1,5}")
                || value.matches("localhost:\\d{1,5}");
    }

    /** 雷电安装目录（含 ldconsole.exe）。 */
    public String home() {
        String env = AndroidCollector.setting("LDPLAYER_HOME", "");
        List<String> candidates = new ArrayList<>();
        if (configuredHome != null && !configuredHome.isBlank()) candidates.add(configuredHome);
        if (!env.isEmpty()) candidates.add(env);
        candidates.addAll(DEFAULT_HOMES);
        for (String candidate : candidates) {
            if (Files.isRegularFile(Path.of(candidate, "ldconsole.exe"))) {
                return Path.of(candidate).toAbsolutePath().normalize().toString();
            }
        }
        return Path.of(candidates.get(0)).toAbsolutePath().normalize().toString();
    }

    private Path ldconsole() {
        return Path.of(home(), "ldconsole.exe");
    }

    public String effectiveSerial() {
        return configuredSerial == null || configuredSerial.isBlank() ? "emulator-5554" : configuredSerial.trim();
    }

    public int effectiveAdbPort() {
        return configuredAdbPort;
    }

    /** 实例标题（ldconsole list3 第二个字段）；配置为空时回退为默认显示名。 */
    public String displayName() {
        if (instanceName != null && !instanceName.isBlank()) return instanceName;
        return "雷电模拟器 " + instanceIndex;
    }

    public Status status(String deviceCode) {
        String requested = deviceCode == null ? "" : deviceCode.trim();
        // 请求的是别的模拟器（例如蓝叠 127.0.0.1:5556）时，雷电的 ldconsole 状态与它无关，
        // 只按 ADB 是否存在 + 是否装了目标应用来判断，避免把雷电的「实例未启动」套到蓝叠上。
        if (isEmulatorSerial(requested) && !requested.equals(effectiveSerial())) {
            return adbDeviceStatus(requested);
        }
        String serial = effectiveSerial();
        boolean running = instanceRunning();
        boolean online = false;
        boolean appInstalled = false;
        String message;
        try {
            online = AndroidCollector.current().isOnline(serial);
            if (online) appInstalled = isTargetAppInstalled(serial);
        } catch (Exception e) {
            message = "检查模拟器连接失败: " + e.getMessage();
            return new Status(enabled, displayName(), serial, configuredAdbPort, appiumUrl,
                    false, running, false, false, null, null, null, message);
        }
        if (!running) {
            message = "雷电实例未启动，请运行 " + startScript + " 或点击启动";
        } else if (!online) {
            message = "雷电实例已启动但 ADB 未就绪，请确认雷电设置中已开启「ADB调试（本地连接）」并使用端口 "
                    + adbLocalPort();
        } else if (!appInstalled) {
            String appPackage = DeviceProfiles.appPackage(serial);
            message = "ADB 已就绪，但设备上未安装" + DeviceProfiles.displayName(appPackage)
                    + "（" + appPackage + "）";
        } else {
            message = "雷电模拟器已就绪";
        }
        if (deviceCode != null && !deviceCode.isBlank()
                && isEmulatorSerial(deviceCode.trim())
                && !deviceCode.trim().equals(serial)) {
            message += "；当前登记设备 " + deviceCode.trim() + " 与运行实例 " + serial + " 不一致";
        }
        return new Status(enabled, displayName(), serial, configuredAdbPort, appiumUrl,
                online, running, appInstalled, false, null, null, null, message);
    }

    /**
     * 非雷电模拟器（蓝叠 / 其它 ADB 直连设备）的状态：只看 ADB 连通与目标应用是否安装。
     *
     * <p>这类设备没有 ldconsole 实例可查，「runtimeReady」直接用在线状态表达，
     * 前端沿用同一套字段就不会出现「在线但未就绪」的误判。</p>
     */
    private Status adbDeviceStatus(String serial) {
        boolean online = false;
        boolean installed = false;
        try {
            online = AndroidCollector.current().isOnline(serial);
            if (online) installed = isTargetAppInstalled(serial);
        } catch (Exception e) {
            return new Status(enabled, adbDeviceName(serial), serial, configuredAdbPort, appiumUrl,
                    false, false, false, false, null, null, null,
                    "检查设备连接失败: " + e.getMessage());
        }
        String appPackage = DeviceProfiles.appPackage(serial);
        String message;
        if (!online) {
            message = "设备未连接：请确认 adb devices 里能看到 " + serial
                    + "（模拟器需先启动并开启 ADB 调试）";
        } else if (!installed) {
            message = "ADB 已就绪，但设备上未安装" + DeviceProfiles.displayName(appPackage)
                    + "（" + appPackage + "）";
        } else {
            message = "ADB 设备已就绪（" + DeviceProfiles.displayName(appPackage) + "）";
        }
        return new Status(enabled, adbDeviceName(serial), serial, configuredAdbPort, appiumUrl,
                online, online, installed, false, null, null, null, message);
    }

    /** 非雷电设备的展示名：带 IP 的用地址标注，其余用序列号。 */
    private String adbDeviceName(String serial) {
        if (serial != null && serial.matches("(?:\\d{1,3}\\.){3}\\d{1,3}:\\d{1,5}")) {
            return "模拟器 " + serial;
        }
        return "ADB 设备 " + serial;
    }

    /**
     * 启动/复用雷电实例并等待 ADB 就绪。串行执行，避免并发任务重复拉起实例。
     */
    public synchronized Status start() {
        if (instanceRunning() && adbReady()) return status(null);
        Path script = resolveStartScript();
        if (!Files.isRegularFile(script)) {
            return statusWithError("找不到模拟器启动脚本: " + script);
        }
        List<String> command = new ArrayList<>();
        command.add(powershellExecutable());
        command.addAll(List.of("-NoLogo", "-NoProfile", "-ExecutionPolicy", "Bypass",
                "-File", script.toString(), "-NoPreview"));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(Path.of(System.getProperty("user.dir", ".")).toFile());
        builder.redirectErrorStream(true);
        Process process = null;
        try {
            process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.MINUTES)) {
                return statusWithError("模拟器启动超时（10 分钟）: " + tail(output));
            }
            if (process.exitValue() != 0) {
                return statusWithError("模拟器启动失败: " + tail(output));
            }
            Status started = status(null);
            if (!started.online() || !started.runtimeReady()) {
                return statusWithError("启动脚本已返回，但模拟器未完成校验: " + started.message());
            }
            return started;
        } catch (IOException e) {
            return statusWithError("无法执行模拟器启动脚本: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return statusWithError("模拟器启动被中断");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    /** 雷电窗口本身就是预览；返回把窗口置前的命令，不再依赖 scrcpy。 */
    public String mirrorCommand(String deviceCode) {
        String requested = deviceCode == null ? "" : deviceCode.trim();
        if (isEmulatorSerial(requested) && !requested.equals(effectiveSerial())) {
            // 蓝叠等设备没有 ldconsole，置前只能在它自己的多开管理器里点。
            return String.join("\n",
                    "# " + requested + " 不是雷电实例，不能用 ldconsole 置前",
                    "# 蓝叠：在 BlueStacks 多开管理器里启动该实例，画面直接在它自己的窗口里操作",
                    "# 采集设备号: " + requested
                            + "，目标应用: " + DeviceProfiles.appPackage(requested));
        }
        Path console = ldconsole();
        String executable = Files.isRegularFile(console) ? console.toString() : "ldconsole";
        return String.join("\n",
                "# 雷电自带窗口即预览，下面的命令会启动（或复用）实例并把窗口置前",
                "& \"" + executable + "\" launch --index " + instanceIndex,
                "# 采集设备号: " + effectiveSerial() + "，ADB 端口: " + configuredAdbPort);
    }

    private Status statusWithError(String message) {
        Status current = status(null);
        return new Status(current.enabled(), current.instanceName(), current.serial(),
                current.adbServerPort(), current.appiumUrl(), current.online(),
                current.runtimeReady(), current.appLaunchVerified(), current.calibrationReady(),
                current.startupManifest(), current.deploymentManifest(), current.calibrationPath(),
                message);
    }

    /** 雷电 ADB 本地端口：实例 0 为 5555，之后每个实例 +2。 */
    private int adbLocalPort() {
        return 5555 + instanceIndex * 2;
    }

    private boolean adbReady() {
        try {
            return AndroidCollector.current().isOnline(effectiveSerial());
        } catch (Exception e) {
            return false;
        }
    }

    /** ldconsole isrunning 输出 running / stop。 */
    private boolean instanceRunning() {
        if (!Files.isRegularFile(ldconsole())) return false;
        try {
            Result result = exec(List.of(ldconsole().toString(), "isrunning",
                    "--index", Integer.toString(instanceIndex)), 15, consoleCharset());
            return result.exit == 0 && result.out.toLowerCase(Locale.ROOT).contains("running");
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isTargetAppInstalled(String serial) {
        Process process = null;
        String appPackage = DeviceProfiles.appPackage(serial);
        try {
            process = AndroidCollector.current()
                    .adb("-s", serial, "shell", "pm", "path", appPackage)
                    .redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0
                    && output.contains("package:");
        } catch (Exception e) {
            return false;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
        }
    }

    private Path resolveStartScript() {
        Path path = Path.of(startScript);
        if (path.isAbsolute()) return path;
        return Path.of(System.getProperty("user.dir", "."), startScript).toAbsolutePath().normalize();
    }

    /** 优先 PowerShell 7（pwsh），未安装时退回系统自带的 Windows PowerShell 5.1。 */
    private static String powershellExecutable() {
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (dir.isBlank()) continue;
                Path candidate = Path.of(dir, "pwsh.exe");
                if (Files.isRegularFile(candidate)) return candidate.toString();
            }
        }
        return "powershell.exe";
    }

    private static Charset consoleCharset() {
        try {
            return Charset.isSupported("GBK") ? Charset.forName("GBK") : StandardCharsets.UTF_8;
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }

    private record Result(int exit, String out) {
    }

    private static Result exec(List<String> command, long timeoutSeconds, Charset charset)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            byte[] bytes;
            try (var stream = process.getInputStream()) {
                bytes = stream.readAllBytes();
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(-1, new String(bytes, charset));
            }
            return new Result(process.exitValue(), new String(bytes, charset));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String tail(String output) {
        if (output == null || output.isBlank()) return "(no output)";
        String[] lines = output.trim().split("\\R");
        List<String> last = Arrays.asList(lines).subList(Math.max(0, lines.length - 8), lines.length);
        return String.join(" | ", last);
    }
}
