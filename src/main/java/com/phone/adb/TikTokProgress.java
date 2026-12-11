package com.phone.adb;

import java.util.function.Consumer;
import java.util.logging.Logger;

/** A worker-local progress sink, removed before an executor thread is reused. */
public final class TikTokProgress {
    public record Update(String detail,boolean immediate) { }
    private static final ThreadLocal<Consumer<Update>> SINK = new ThreadLocal<>();
    private TikTokProgress() { }
    public static AutoCloseable listen(Consumer<Update> sink) {
        Consumer<Update> previous = SINK.get(); SINK.set(sink);
        return () -> { if (previous == null) SINK.remove(); else SINK.set(previous); };
    }
    public static void report(String message) {
        publish(message,false);
    }
    public static void reportImportant(String message) { publish(message,true); }
    private static void publish(String message,boolean immediate) {
        Consumer<Update> sink = SINK.get();
        if (sink != null) try { sink.accept(new Update(message,immediate)); }
        catch (RuntimeException error) { Logger.getLogger(TikTokProgress.class.getName()).warning("TikTok 进度日志保存失败: " + error.getClass().getSimpleName()); }
    }
}
