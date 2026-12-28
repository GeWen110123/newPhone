package com.phone.module.service;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A device lease belongs to one worker; renewal/release must compare its token. */
@Service
public class DeviceLeaseService {
    private static final Logger LOG = Logger.getLogger(DeviceLeaseService.class.getName());
    /**
     * 租约时长。原来是 5 分钟，强杀进程（Stop-Process -Force 不触发 shutdown hook）后
     * 这个锁会一直占着，调度器每分钟都只打一行"设备占用中"，要白等 5 分钟才能继续派任务。
     * 2026-12-03 连续重启 4 次，每次都撞上。收紧到 90 秒：续期每 30 秒一次，
     * 仍有 3 次机会，正常运行时不会误失锁。
     */
    private static final long LEASE_SECONDS = 90L;
    private static final long RENEW_INTERVAL_SECONDS = 30L;
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>(
            "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('expire',KEYS[1]," + LEASE_SECONDS + ") else return 0 end", Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>(
            "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end", Long.class);
    private final RedisTemplate<Object, Object> redis;

    public DeviceLeaseService(RedisTemplate<Object, Object> redis) { this.redis = redis; }

    public static String key(String deviceId) {
        if (deviceId == null || deviceId.trim().isEmpty()) throw new IllegalArgumentException("设备 ID 不能为空");
        return "douyin:device:lock:" + deviceId;
    }

    public boolean isHeld(String key) { return !Boolean.FALSE.equals(redis.hasKey(key)); }

    public String acquire(String key) {
        String token = UUID.randomUUID().toString();
        // Renew while alive; an abruptly stopped JVM must not block this device for long.
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, token, LEASE_SECONDS, TimeUnit.SECONDS)) ? token : null;
    }

    public boolean renew(String key, String token) {
        return token != null && Long.valueOf(1).equals(redis.execute(RENEW, Collections.singletonList(key), token));
    }

    public void release(String key, String token) {
        if (token != null) redis.execute(RELEASE, Collections.singletonList(key), token);
    }

    public AutoCloseable keepAlive(String key, String token) {
        if (!renew(key, token)) throw new IllegalStateException("设备锁已失效，取消采集: " + key);
        Thread worker = Thread.currentThread();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "device-lease-renewal");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                if (!renew(key, token)) {
                    LOG.severe("设备锁所有权丢失，停止当前采集: " + key);
                    worker.interrupt();
                    timer.shutdown();
                }
            } catch (Exception e) {
                LOG.log(Level.SEVERE, "设备锁续期失败，停止当前采集: " + key, e);
                worker.interrupt();
                timer.shutdown();
            }
        }, 1, RENEW_INTERVAL_SECONDS, TimeUnit.SECONDS);
        return () -> {
            timer.shutdownNow();
            timer.awaitTermination(10, TimeUnit.SECONDS);
        };
    }
}
