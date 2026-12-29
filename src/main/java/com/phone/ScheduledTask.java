package com.phone;


import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.phone.common.core.redis.RedisCache;
import com.phone.adb.SearchGuard;
import com.phone.adb.DeviceHealthGuard;
import com.phone.adb.DeviceProfiles;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.phone.common.utils.StringUtils;
import com.phone.module.domain.*;
import com.phone.module.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import javax.annotation.PostConstruct;


@EnableScheduling
@Configuration
@ConditionalOnProperty(prefix = "phone", name = "scheduler-enabled", havingValue = "true")
public class ScheduledTask {
    /**
     * 前端只允许指定一台设备调试（历史行为）；现在同一后端要同时服务雷电（抖音）和蓝叠（TikTok），
     * 所以按逗号分隔支持多台：{@code emulator-5554,127.0.0.1:5556}。留空表示不限制设备。
     */
    @Value("${phone.scheduler-device-id:}")
    private String schedulerDeviceIds;

    /** 冷却提示日志的节流时间，避免每分钟刷屏。 */
    private long lastCooldownNotice = 0L;

    /** 设备熔断提示日志的节流时间。 */
    private long lastDevicePauseNotice = 0L;

    /** 已经提示过「抖音号是昵称占位符」的任务，避免每分钟重复刷屏。 */
    private final Set<Long> placeholderWarned = new HashSet<>();

    /** 允许调度的设备码集合；为空表示不限设备（沿用旧行为）。 */
    private Set<String> deviceScope() {
        Set<String> scope = new HashSet<>();
        if (StringUtils.isBlank(schedulerDeviceIds)) return scope;
        for (String code : schedulerDeviceIds.split(",")) {
            String trimmed = code.trim();
            if (!trimmed.isEmpty()) scope.add(trimmed);
        }
        return scope;
    }

    /** 是否处于「指定设备」模式：这种模式下跳过的全量维护任务与设备无关，不能跟着跳过。 */
    private boolean isDeviceScoped() {
        return !deviceScope().isEmpty();
    }

    private boolean includesDevice(VideoTags task) {
        Set<String> scope = deviceScope();
        return !DeviceProfiles.isTikTok(task.getDevId()) && (scope.isEmpty() || scope.contains(task.getDevId()));
    }

    @Autowired
    private IStrategyTemplateService strategyTemplateService;
    @Autowired
    private IStrategyLogService strategyLogService;
    @Autowired
    private IDeviceService deviceService;
    @Autowired
    private IVideoTagsService videoTagsService;
    @Autowired
    private DouyinVideoService douyinVideoService;
    @Autowired
    private RedisTemplate redisTemplate;
    @Autowired
    private DeviceLeaseService deviceLeases;
    @Autowired
    private IAccountService accountService;
    @Autowired
    private IVideoService videoService;
    @Autowired
    private IRunLogService runLogService;
    @Autowired
    private ICommentService commentService;
    @Autowired
    private CommentArchiveService commentArchiveService;
    @Autowired
    private IAddressVideoService addressVideoService;

    /**
     * 策略执行表
     */
    @Scheduled(cron = "0 0 0 * * ?")
    private void configureTasks() {
        if (isDeviceScoped()) return;
        StrategyTemplate strategyTemplate = strategyTemplateService.selectStrategyTemplateById(1l);
        Set<String> devIdList = new HashSet<>();
        if (StringUtils.isNotEmpty(strategyTemplate.getAllDevIds())) {
            devIdList.addAll(Arrays.asList(strategyTemplate.getAllDevIds().split(",")));
        }

        // 将 List<String> 转换为 List<Long>
        List<Long> devIdLongList = devIdList.stream()
                .map(devId -> Long.parseLong(devId.trim()))  // 转换为 Long
                .collect(Collectors.toList());

        // 遍历 List<Long> 执行操作
        for (Long devId : devIdLongList) {
            // 处理 Long 类型的 devId
            System.out.println("设备 ID: " + devId);


            // 处理 Long 类型的 devId
            Device device = deviceService.selectDeviceById(devId);
            System.out.println("设备 ID: " + devId);
            StrategyLog taskLog = new StrategyLog();
            taskLog.setExecuteTime(new Date());
            taskLog.setStrategyId(strategyTemplate.getId());
            taskLog.setTargetId(devId);
            taskLog.setStatus("success");//为返回结果数据
            taskLog.setLogDetail("设备" + device.getDeviceName() + "进行:" + strategyTemplate.getStrategyName() + "任务操作");

            strategyLogService.insertStrategyLog(taskLog);

        }
    }


    /**
     * 视频执行表
     */
    @Scheduled(cron = "0 */1 * * * ?")
    private void douyinTasks() throws JsonProcessingException {
        recoverAbnormalTasks();
        // 搜索风控冷却期间不下发任务：避免为了"试一下"反复冷启动抖音、点开搜索框。
        if (SearchGuard.isCoolingDown()) {
            long remainSeconds = SearchGuard.cooldownRemainingMs() / 1000;
            if (System.currentTimeMillis() - lastCooldownNotice > 120_000L) {
                lastCooldownNotice = System.currentTimeMillis();
                String window = remainSeconds >= 3600
                        ? (remainSeconds / 3600) + " 小时 " + (remainSeconds % 3600 / 60) + " 分"
                        : remainSeconds + " 秒";
                String head = SearchGuard.isDailyExhausted()
                        ? "今日搜索配额已用尽，暂停下发采集任务，距次日配额重置约 "
                        : "搜索风控冷却中，暂停下发采集任务，剩余约 ";
                java.util.logging.Logger.getLogger(ScheduledTask.class.getName()).warning(
                        head + window + "（" + SearchGuard.cooldownReason() + "）");
            }
            return;
        }
        // 设备熔断期间同样不下发：抖音连续崩溃时继续派任务只会白白消耗每个任务的重试次数。
        if (DeviceHealthGuard.isPaused()) {
            long remainSeconds = DeviceHealthGuard.pauseRemainingMs() / 1000;
            if (System.currentTimeMillis() - lastDevicePauseNotice > 120_000L) {
                lastDevicePauseNotice = System.currentTimeMillis();
                java.util.logging.Logger.getLogger(ScheduledTask.class.getName()).warning(
                        "设备熔断中，暂停下发采集任务，剩余约 " + remainSeconds + " 秒（"
                                + DeviceHealthGuard.pauseReason() + "）");
            }
            return;
        }
        VideoTags videoTags = new VideoTags();
        videoTags.setStatus("0");
        Set<String> scope = deviceScope();
        // 只指定一台设备时仍走库里的精确过滤（省一次全表扫描）；多设备时交给 includesDevice。
        if (scope.size() == 1) videoTags.setDevId(scope.iterator().next());
        List<VideoTags> list = videoTagsService.selectVideoTagsListASC(videoTags);

        // 同一设备一次只跑一个任务：锁被占用的设备只提示一次，不能按任务条数刷屏。
        Set<String> busyDevices = new HashSet<>();

        for (VideoTags tags : list) {
            if (!includesDevice(tags)) continue;
            if (!"0".equals(tags.getStatus())) {
                continue;
            }
            if (tags.getRunNum() != null && tags.getRunNum() >= 30) {
                // Retry exhaustion is a failure, not successful completion.
                tags.setStatus("3");
                videoTagsService.updateVideoTags(tags);
                continue;
            }
            // 抖音号没抓到时采集端会写 "NICKNAME_昵称" 占位符，这种值拿去搜索永远匹配不到账号，
            // 派下去只会把 30 次重试烧光。这里跳过并提示补数据，不消耗重试次数。
            if (tags.getDouyinId() != null && tags.getDouyinId().startsWith("NICKNAME_")) {
                if (placeholderWarned.add(tags.getId())) {
                    java.util.logging.Logger.getLogger(ScheduledTask.class.getName()).warning(
                            "跳过任务 " + tags.getId() + "：抖音号是昵称占位符（" + tags.getDouyinId()
                                    + "），无法精确搜索，请在任务里补全真实抖音号");
                }
                continue;
            }

            String devId = tags.getDevId();
            if (busyDevices.contains(devId)) continue;
            String lockKey = "douyin:device:lock:" + devId;
            String lockValue;

            try {
                // 🔒 只做一次 Redis 原子操作
                lockValue = deviceLeases.acquire(lockKey);

            } catch (Exception e) {
                // Redis 异常不能影响调度线程
                System.out.println("⚠ Redis异常，跳过设备: " + devId);
                busyDevices.add(devId);
                continue;
            }

            if (lockValue == null) {
//                System.out.println("⛔ 设备占用中，本轮跳过 " + devId + " 的排队任务");
                busyDevices.add(devId);
                continue;   // ❗ 不能 return
            }

            System.out.println("🚀 设备锁成功，开始任务 tagsId=" + tags.getId() + " device=" + devId);


            try {
                // Persist before dispatch: a fast worker must not be overwritten as running.
                tags.setStatus("1");
                tags.setRunNum((tags.getRunNum() == null ? 0L : tags.getRunNum()) + 1);
                if (tags.getTaskId() == null) tags.setTaskId(3L);
                videoTagsService.updateVideoTags(tags);
                RunLog runLog = new RunLog();
                runLog.setDevId(devId);
                runLog.setDouyinId(tags.getDouyinId());
                runLog.setType("启动抖音获取数据");
                runLog.setRuningDetail("启动抖音获取" + tags.getDouyinId() + "数据");
                runLogService.insertRunLog(runLog);
                douyinVideoService.asyncCrawlTask(devId, tags.getDouyinId(), tags, lockKey, lockValue);
            } catch (Exception e) {
                try {
                    tags.setStatus("3");
                    videoTagsService.updateVideoTags(tags);
                } finally {
                    deviceLeases.release(lockKey, lockValue);
                }
                continue;
            }
            // Cache refresh must not release a lease already handed to a worker.
            try {
                updateAccountCache(tags.getDevId(), tags.getDouyinId());
            } catch (Exception e) {
                java.util.logging.Logger.getLogger(ScheduledTask.class.getName()).log(
                        java.util.logging.Level.WARNING, "更新账号缓存失败 task=" + tags.getId(), e);
            }

        }

        // =============================
        // ⭐ 统一兜底机制（循环外）
        // =============================
        recoverAbnormalTasks();
    }

    /**
     * 无可执行任务，恢复异常任务为待执行
     */
    private void recoverAbnormalTasks() {

        VideoTags query = new VideoTags();
        Set<String> scope = deviceScope();
        if (scope.size() == 1) query.setDevId(scope.iterator().next());
        List<VideoTags> listStatus = videoTagsService.selectVideoTagsList(query).stream()
                .filter(this::includesDevice).collect(Collectors.toList());

        // A stopped JVM cannot update status; reclaim only after its device lease expires.
        for (VideoTags task : listStatus) {
            if ("1".equals(task.getStatus())
                    && Boolean.FALSE.equals(redisTemplate.hasKey(DeviceLeaseService.key(task.getDevId())))) {
                task.setStatus(task.getRunNum() != null && task.getRunNum() >= 30 ? "3" : "0");
                videoTagsService.updateVideoTags(task);
            }
        }
        // Other long-running address tasks must not permanently starve a failed publisher.
        long retryBefore = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5);
        for (VideoTags task : listStatus) {
            if ("3".equals(task.getStatus()) && (task.getRunNum() == null || task.getRunNum() < 30)
                    && (task.getUpdateTime() == null || task.getUpdateTime().getTime() <= retryBefore)) {
                task.setStatus("0");
                videoTagsService.updateVideoTags(task);
            }
        }
    }

    /**
     * 回存 把视频数量放进去
     */
    private void updateAccountCache(String devId, String douyinId) throws JsonProcessingException {


        Account account = new Account();
        account.setDevId(devId);
        account.setDouyinId(douyinId);
        List<Account> listAcc = accountService.selectAccountList(account);

        if (listAcc.size() > 0) {
            account = listAcc.get(0);
            ObjectMapper mapper = new ObjectMapper();

            Map<String, Object> map = mapper.readValue(
                    account.getJsonString(),
                    new TypeReference<Map<String, Object>>() {
                    }
            );
// 把视频数量放进去
            map.put("video_count", videoService.countVideos(douyinId));
// Map → JSON 字符串
            String newJson = mapper.writeValueAsString(map);
// 如果需要回存
            Account previousSnapshot = new Account();
            previousSnapshot.setDouyinId(account.getDouyinId());
            previousSnapshot.setOldString(newJson);
            previousSnapshot.setOldTime(account.getUpdateTime());
            accountService.updateAccount(previousSnapshot);
        }
    }


    // Defer repair until the application is ready; never block web/server startup.
    @Scheduled(initialDelay = 30000, fixedDelay = 1800000)
    public void runOnStartup() throws JsonProcessingException {
        if (isDeviceScoped()) return;
        getDouyinidToComment();
    }

    // 每分钟执行一次：把采集到的原始评论快照转存进 comment 表（前端评论页数据源）。
    // 该任务只做数据库内转存，与设备无关，因此不能因单设备调度模式(schedulerDeviceId)而跳过，
    // 否则设备模式下评论永远停留在 address_video.content / video.content 里，页面看不到。
    @Scheduled(cron = "0 */1 * * * ?")
    public void getJson() throws JsonProcessingException {
        getJsonToMysql();
    }

    /**
     * 视频执行表
     */
    private void getDouyinidToComment() throws JsonProcessingException {
        long cursor = 0;
        for (int batch = 0; batch < 100; batch++) {
            Comment query = new Comment();
            query.setId(cursor);
            List<Comment> list = commentService.selectCommentList200(query);

            if (list == null || list.size() == 0) {
                break;
            }

            for (Comment c : list) {
                cursor = Math.max(cursor, c.getId());
                Video v = videoService.selectVideoByUId(c.getUid());

                if (StringUtils.isNotNull(v)) {
                    c.setUserDouyin(v.getDouyinId());
                } else {
                    AddressVideo av = addressVideoService.selectAddressVideoByUid(c.getUid());
                    if (StringUtils.isNotNull(av)) {
                        c.setUserDouyin(av.getDouyinId());
                    }
                }
                if (StringUtils.isNotEmpty(c.getUserDouyin())) commentService.updateComment(c);
            }
        }

    }

    private void getJsonToMysql() {
        // Bound each maintenance pass; failures keep their original raw JSON for retry.
        for (int batch = 0; batch < 100; batch++) {
            List<Video> list = videoService.selectVideoList200(new Video());
            if (list == null || list.isEmpty()) break;
            boolean progress = false;
            for (Video video : list) {
                try { progress |= commentArchiveService.archive(video); }
                catch (Exception e) { archiveFailure(video.getUid(), e); }
            }
            if (!progress) break;
        }
        for (int batch = 0; batch < 100; batch++) {
            List<AddressVideo> list = addressVideoService.selectAddressVideoList200(new AddressVideo());
            if (list == null || list.isEmpty()) break;
            boolean progress = false;
            for (AddressVideo video : list) {
                try { progress |= commentArchiveService.archive(video); }
                catch (Exception e) { archiveFailure(video.getUid(), e); }
            }
            if (!progress) break;
        }
    }

    private void archiveFailure(String uid, Exception e) {
        java.util.logging.Logger.getLogger(ScheduledTask.class.getName()).log(
                java.util.logging.Level.WARNING, "评论转存失败，原数据已保留 uid=" + uid, e);
    }
}
