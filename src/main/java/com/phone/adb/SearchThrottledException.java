package com.phone.adb;

/**
 * 搜索节流/风控异常：本轮不点击搜索，任务应等待重试而不是继续下发。
 *
 * <p>与 {@link DouyinLoginRequiredException} 一样属于"可恢复的业务中断"，
 * 调用方应保留已保存数据、把任务放回待执行队列。</p>
 */
public class SearchThrottledException extends IllegalStateException {
    private final long retryAfterMs;

    public SearchThrottledException(String message, long retryAfterMs) {
        super(message + (retryAfterMs > 0 ? "（约 " + Math.max(1, retryAfterMs / 1000) + " 秒后可再搜索）" : ""));
        this.retryAfterMs = Math.max(0, retryAfterMs);
    }

    public long getRetryAfterMs() {
        return retryAfterMs;
    }
}
