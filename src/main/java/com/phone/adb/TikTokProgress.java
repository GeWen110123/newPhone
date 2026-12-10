package com.phone.adb;

import java.util.function.Consumer;
import java.util.logging.Logger;

/** A worker-local progress sink, removed before an executor thread is reused. */
public final class TikTokProgress {
    private static final ThreadLocal<Consumer<String>> SINK = new ThreadLocal<>();
    private TikTokProgress() { }
    public static AutoCloseable listen(Consumer<String> sink) {
        Consumer<String> previous = SINK.get(); SINK.set(sink);
        return () -> { if (previous == null) SINK.remove(); else SINK.set(previous); };
    }
    public static void report(String message) {
        Consumer<String> sink = SINK.get();
        if (sink != null) try { sink.accept(message); }
        catch (RuntimeException error) { Logger.getLogger(TikTokProgress.class.getName()).warning("TikTok 进度日志保存失败: " + error.getClass().getSimpleName()); }
    }
}
