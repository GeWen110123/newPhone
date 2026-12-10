package com.phone.adb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * ADB 设备发现：把 {@code adb devices} 的结果变成结构化数据。
 *
 * <p>接入蓝叠后同一台机器上会同时挂着多台设备（雷电 {@code emulator-5554}、蓝叠
 * {@code 127.0.0.1:5556}），设备登记和前端「扫描」都以本类为准，不再假设只有一台。</p>
 *
 * <p>只做只读查询（devices / getprop / df / pm list packages），不启动应用、不改设备状态。
 * TikTok 采集链路（{@code TikTokDevice}）也复用这里的 {@link #shell(String, String...)}
 * 下发只读命令，所以 shell 必须对失败返回空串而不是 null，避免调用方直接 NPE。</p>
 */
public final class AdbDeviceScanner {
    private static final long LIST_TIMEOUT_SECONDS = 20;
    private static final long SHELL_TIMEOUT_SECONDS = 15;

    private AdbDeviceScanner() {
    }

    /** adb devices 里的一行原始信息。 */
    public record Entry(String serial, String state) {
    }

    /** 一台可登记设备的完整画像。 */
    public record Profile(
            String serial,
            String state,
            String model,
            String androidVersion,
            String kernelVersion,
            String storageUsage,
            String appPackage,
            String appName,
            String installedPackages) {

        public boolean online() {
            return "device".equals(state);
        }

        public boolean collectable() {
            return collectablePackage() != null;
        }

        /** 设备上可采集的目标应用包名（抖音 / TikTok），没装时返回 null。 */
        public String collectablePackage() {
            return appPackage;
        }
    }

    /**
     * 轻量扫描：只跑 {@code adb devices}，用于刷新设备在线状态。
     *
     * <p>设备不可用时返回空列表而不是抛异常——列表页刷新失败不应该让整页报错。</p>
     */
    public static List<Entry> list() {
        List<Entry> entries = new ArrayList<>();
        String output;
        try {
            output = exec(new ProcessBuilder(AndroidCollector.current().adbPrefix())
                    .redirectErrorStream(true), List.of("devices"), LIST_TIMEOUT_SECONDS);
        } catch (Exception e) {
            return entries;
        }
        for (String raw : output.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("List of devices") || line.startsWith("*")) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2) continue;
            entries.add(new Entry(parts[0], parts[1]));
        }
        return entries;
    }

    /** 序列号 → 状态（device / offline / unauthorized）。 */
    public static java.util.Map<String, String> states() {
        java.util.Map<String, String> states = new java.util.LinkedHashMap<>();
        for (Entry entry : list()) states.put(entry.serial(), entry.state());
        return states;
    }

    /**
     * 探测单台设备的型号、系统版本、内核版本、数据分区占用和已装目标应用。
     *
     * <p>离线/未授权的设备只返回序列号与状态，不做后续查询（这些命令必然超时）。</p>
     */
    public static Profile describe(String serial) {
        String state = stateOf(serial);
        if (!"device".equals(state)) {
            return new Profile(serial, state, null, null, null, null, null, null, null);
        }
        String model = shell(serial, "getprop ro.product.model");
        String android = shell(serial, "getprop ro.build.version.release");
        String kernel = shell(serial, "uname -r");
        String storage = storageUsage(serial);
        String packages = shell(serial, "pm list packages");
        String appPackage = DeviceProfiles.detectPackage(packages);
        return new Profile(serial, state, blankToNull(model), blankToNull(android),
                blankToNull(kernel), storage, appPackage,
                appPackage == null ? null : DeviceProfiles.displayName(appPackage),
                packages == null ? null : summarizePackages(packages));
    }

    private static String stateOf(String serial) {
        for (Entry entry : list()) {
            if (entry.serial().equals(serial)) return entry.state();
        }
        return "offline";
    }

    /**
     * 数据分区占用，格式 {@code 3.2G/8.0G (40%)}。
     *
     * <p>不同 ROM 的 {@code df} 列顺序不完全一致，所以按「含 % 的列」和「含 /data 的行」定位，
     * 取不到时返回 null，不让设备登记因为一个展示字段失败。</p>
     */
    private static String storageUsage(String serial) {
        String output = shell(serial, "df -h /data");
        if (output == null || output.isBlank()) return null;
        String[] lines = output.trim().split("\\R");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("Filesystem")) continue;
            String[] cols = trimmed.split("\\s+");
            if (cols.length < 4) continue;
            String size = null;
            String used = null;
            String percent = null;
            for (String col : cols) {
                if (col.endsWith("%")) percent = col;
                else if (col.matches("\\d+(\\.\\d+)?[KMGT]?")) {
                    if (size == null) size = col;
                    else if (used == null) used = col;
                }
            }
            if (size != null && used != null) {
                return used + "/" + size + (percent == null ? "" : " (" + percent + ")");
            }
        }
        return null;
    }

    /** pm list packages 输出太长，只留命中目标应用与总量，写库/回显都够用。 */
    private static String summarizePackages(String output) {
        int total = 0;
        List<String> hits = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String value = line.trim();
            if (!value.startsWith("package:")) continue;
            total++;
            String name = value.substring("package:".length());
            if (DeviceProfiles.isCollectable(name)) hits.add(name);
        }
        return "共 " + total + " 个应用"
                + (hits.isEmpty() ? "，未发现抖音/TikTok" : "，目标应用 " + String.join("、", hits));
    }

    /**
     * 连接一台网络设备（局域网里的模拟器）。
     *
     * <p>蓝叠默认只监听 127.0.0.1，需要在那台机器上把端口映射出来才能远程连接；
     * 雷电默认监听 0.0.0.0，同一网段可直接连。这里只负责发起 {@code adb connect}，
     * 是否连得上由返回文本体现（{@code connected to} / {@code cannot connect}）。</p>
     */
    public static String connect(String endpoint) {
        if (endpoint == null || !endpoint.trim().matches("(?:\\d{1,3}\\.){3}\\d{1,3}:\\d{1,5}")) {
            return "地址格式应为 IP:端口，例如 192.168.1.20:5555";
        }
        String value = endpoint.trim();
        try {
            return exec(new ProcessBuilder(AndroidCollector.current().adbPrefix())
                    .redirectErrorStream(true), List.of("connect", value), LIST_TIMEOUT_SECONDS).trim();
        } catch (Exception e) {
            return "adb connect 失败: " + e.getMessage();
        }
    }

    /**
     * 在指定设备上下发一条只读 shell 命令。
     *
     * <p>参数可以写成整串（{@code "pm list packages"}），也可以按 token 拆开
     * （{@code "pm", "list", "packages"}），统一拼成一条命令交给 {@code adb shell}。
     * 失败时返回空串：设备登记靠 null 判空，TikTok 采集链路直接 split 输出，
     * 返回 null 会让后者在建会话阶段就 NPE。</p>
     */
    public static String shell(String serial, String... arguments) {
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("设备码不能为空");
        if (arguments == null || arguments.length == 0) return "";
        String command = String.join(" ", arguments);
        if (command.isBlank()) return "";
        try {
            List<String> prefix = new ArrayList<>(AndroidCollector.current().adbPrefix());
            prefix.add("-s");
            prefix.add(serial);
            prefix.add("shell");
            prefix.add(command);
            return exec(new ProcessBuilder(prefix).redirectErrorStream(true), List.of(), SHELL_TIMEOUT_SECONDS);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 执行命令并读取全部输出。
     *
     * <p>输出可能很大（{@code pm list packages} 有几百 KB），必须先并发读管道再等在退出上，
     * 否则管道缓冲写满后进程会卡在写、这边卡在等，双双超时。</p>
     */
    private static String exec(ProcessBuilder builder, List<String> extraArguments, long timeoutSeconds)
            throws IOException, InterruptedException {
        // ProcessBuilder(List) 直接持有传入的列表，而 adbPrefix() 返回的是不可变 List.of(...)，
        // 在原 builder 上 add 会抛 UnsupportedOperationException（message 为 null，极难定位）。
        List<String> command = new ArrayList<>(builder.command());
        command.addAll(extraArguments);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        java.util.concurrent.CompletableFuture<byte[]> output =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try (var stream = process.getInputStream()) {
                        return stream.readAllBytes();
                    } catch (IOException e) {
                        return new byte[0];
                    }
                });
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            return new String(output.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
        } catch (java.util.concurrent.ExecutionException
                 | java.util.concurrent.TimeoutException e) {
            return "";
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
