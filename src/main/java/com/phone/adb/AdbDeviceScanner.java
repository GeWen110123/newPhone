package com.phone.adb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 只使用已有 ADB 服务，不重启服务或断开其他设备。 */
public final class AdbDeviceScanner {
    private AdbDeviceScanner() {}

    public static Map<String, String> states() {
        Map<String, String> states = new LinkedHashMap<>();
        for (String line : run("devices").split("\\R")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length >= 2 && Set.of("device", "offline", "unauthorized", "recovery")
                    .contains(columns[1])) states.put(columns[0], columns[1]);
        }
        return states;
    }

    public static String connect(String endpoint) {
        if (endpoint == null || !endpoint.matches("(?:localhost|(?:\\d{1,3}\\.){3}\\d{1,3}):\\d{1,5}")) {
            throw new IllegalArgumentException("ADB 地址必须为 IP:端口");
        }
        int port = Integer.parseInt(endpoint.substring(endpoint.lastIndexOf(':') + 1));
        if (port < 1 || port > 65535) throw new IllegalArgumentException("无效的 ADB 端口");
        return run("connect", endpoint);
    }

    public static String shell(String serial, String... arguments) {
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("设备码不能为空");
        List<String> args = new ArrayList<>(List.of("-s", serial, "shell"));
        args.addAll(Arrays.asList(arguments));
        return run(args.toArray(String[]::new)).trim();
    }

    private static String run(String... arguments) {
        Process process = null;
        Path outputFile = null;
        try {
            // pm list packages 等输出可能超过 Windows 管道缓冲区，避免先 waitFor 后读取造成死锁。
            outputFile = Files.createTempFile("phone-adb-", ".log");
            process = AndroidCollector.current().adb(arguments).redirectErrorStream(true).redirectOutput(outputFile.toFile()).start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) throw new IOException("ADB 命令超时");
            String output = Files.readString(outputFile, StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException(output.trim());
            return output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ADB 操作已取消", e);
        } catch (IOException e) {
            throw new IllegalStateException("ADB 操作失败: " + e.getMessage(), e);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (outputFile != null) try { Files.deleteIfExists(outputFile); } catch (IOException ignored) { }
        }
    }
}
