package com.phone.adb;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import javax.annotation.PostConstruct;

/**
 * 把 {@code phone.search-guard.*} 配置注入静态节流器 {@link SearchGuard}。
 *
 * <p>采集类（DouyinCrawler 等）由业务代码直接 new 出来，无法注入 Bean，
 * 因此节流状态放在静态工具类里，这里只负责在启动时下发配置。</p>
 */
@Configuration
public class SearchPacingConfig {
    @Value("${phone.search-guard.min-interval-seconds:25}")
    private long minIntervalSeconds;
    @Value("${phone.search-guard.jitter-seconds:20}")
    private long jitterSeconds;
    @Value("${phone.search-guard.max-per-hour:15}")
    private int maxPerHour;
    @Value("${phone.search-guard.max-per-day:80}")
    private int maxPerDay;
    @Value("${phone.search-guard.block-cooldown-seconds:900}")
    private long blockCooldownSeconds;
    @Value("${phone.device-guard.crash-threshold:3}")
    private int crashThreshold;
    @Value("${phone.device-guard.pause-seconds:900}")
    private long devicePauseSeconds;

    @PostConstruct
    public void apply() {
        SearchGuard.configure(
                minIntervalSeconds * 1000L,
                jitterSeconds * 1000L,
                maxPerHour,
                maxPerDay,
                blockCooldownSeconds * 1000L);
        DeviceHealthGuard.configure(crashThreshold, devicePauseSeconds);
    }
}
