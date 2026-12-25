package com.phone.adb;

import java.util.*;
import java.util.concurrent.CancellationException;

/** 普通步骤错误保留为采集结果；设备断连和主动取消仍向上抛出。 */
public final class TikTokCollectionRecovery {
    private TikTokCollectionRecovery() { }

    public static boolean mustStop(Throwable error) {
        if (Thread.currentThread().isInterrupted()) return true;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof InterruptedException || cause instanceof CancellationException) return true;
            String type = cause.getClass().getSimpleName();
            if (Set.of("NoSuchSessionException", "SessionNotCreatedException", "UnreachableBrowserException").contains(type)) return true;
            String message = Objects.toString(cause.getMessage(), "").toLowerCase(Locale.ROOT);
            for (String marker : List.of("device offline", "device not found", "no devices/emulators found",
                    "device unauthorized", "device is not connected", "invalid session id", "socket hang up",
                    "instrumentation process is not running", "tiktok_ui_error:connection_closed",
                    "设备离线", "设备断开", "设备未授权", "模拟器异常", "模拟器已关闭", "模拟器未启动",
                    "adb 页面读取失败", "adb 命令超时", "采集已取消", "操作已取消")) {
                if (message.contains(marker)) return true;
            }
            if (message.matches("(?s).*device ['\"].+['\"] not found.*")) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public static void record(Map<String, Object> data, String stage, Exception error) {
        Map<String, String> errors = (Map<String, String>) data.computeIfAbsent("collection_errors", unused -> new LinkedHashMap<String, String>());
        String message = Objects.toString(error.getMessage(), error.getClass().getSimpleName());
        errors.put(stage, message);
        data.put("collection_has_errors", true);
        TikTokProgress.reportImportant(stage + "失败，记录实际结果并继续后续流程：" + message);
    }
}
