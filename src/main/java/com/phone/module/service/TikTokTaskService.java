package com.phone.module.service;

import com.phone.adb.*;
import com.phone.module.domain.RunLog;
import com.phone.module.domain.VideoTags;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/** TikTok 自有任务收尾，不触碰抖音搜索配额、熔断器和账号完成判定。 */
@Service
public class TikTokTaskService {
    private static final Logger LOG = Logger.getLogger(TikTokTaskService.class.getName());
    private final DeviceLeaseService leases;
    private final IVideoTagsService tasks;
    private final IRunLogService logs;
    private final TikTokStorageService storage;

    public TikTokTaskService(DeviceLeaseService leases, IVideoTagsService tasks, IRunLogService logs, TikTokStorageService storage) {
        this.leases = leases; this.tasks = tasks; this.logs = logs; this.storage = storage;
    }

    protected TikTokCrawler open(String serial) throws Exception {
        return TikTokCrawler.connect(serial);
    }

    public TikTokCrawler.Result crawl(String serial, String username, String options) throws Exception {
        if (!DeviceProfiles.isTikTok(serial)) throw new IllegalArgumentException("当前设备未配置为 TikTok");
        String tags = options == null || options.isBlank() ? "基本信息" : options;
        if(tags.contains("地址")) {
            try(TikTokCrawler crawler=open(serial)){return crawler.location(username,tags,storage);}
        }
        if (tags.contains("附近") || tags.contains("综合视频") || tags.contains("粉丝") || tags.contains("关注")) {
            throw new IllegalArgumentException("TikTok 当前支持账号基本信息、作品及评论任务；此任务类型尚未适配: " + tags);
        }
        String user = TikTokIdentity.username(username);
        try (TikTokCrawler crawler = open(serial)) {
            Map<String, Object> profile = crawler.accountOrFallback(user);
            boolean profileSaved=crawler.runStep(profile,"保存账号资料",()->storage.saveAccount(serial, user, profile));
            boolean withVideos = tags.contains("视频") || tags.contains("评论") || tags.contains("前六条");
            if (!withVideos) {
                boolean complete=profileSaved && !Boolean.TRUE.equals(profile.get("collection_has_errors"));
                return new TikTokCrawler.Result(List.of(profile), complete, complete?"TikTok 账号基本信息已保存":"账号资料步骤已执行，失败原因已记录，未获取的字段保持缺失");
            }
            TikTokCrawler.Result result = crawler.videos(user, tags, profile, storage);
            crawler.runStep(profile,"保存最终账号资料",()->storage.saveAccount(serial, user, profile));
            return result;
        }
    }

    public void execute(String serial, String username, VideoTags task, String lockKey, String token) {
        RunLog log = new RunLog();
        log.setDevId(serial); log.setDouyinId(username); log.setType("TikTok采集");
        java.util.concurrent.atomic.AtomicLong lastProgress = new java.util.concurrent.atomic.AtomicLong();
        try (AutoCloseable lease = leases.keepAlive(lockKey, token);
             AutoCloseable progressScope = TikTokProgress.listen(update -> {
                 long now = System.currentTimeMillis();
                 if (!update.immediate() && now - lastProgress.get() < 30000) return;
                 lastProgress.set(now);
                 RunLog entry = new RunLog(); entry.setDevId(serial); entry.setDouyinId(targetKey(username,task.getTags()));
                 entry.setType("TikTok采集进度"); entry.setRuningDetail("task=" + task.getId() + " " + update.detail()); logs.insertRunLog(entry);
             })) {
            log.setDouyinId(targetKey(username,task.getTags()));
            TikTokCrawler.Result result = crawl(serial, username, task.getTags());
            task.setStatus("2");
            log.setRuningDetail((result.complete()?"":"本轮流程已结束，未核验全部数据完整；")+result.message());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            boolean stopped=TikTokCollectionRecovery.mustStop(e);
            task.setStatus(stopped?"3":"2");
            log.setRuningDetail((stopped?"TikTok 采集中断: ":"TikTok 本轮流程已结束，部分步骤失败: ") + e.getMessage());
            LOG.log(Level.WARNING, "TikTok task=" + task.getId() + " device=" + serial, e);
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                if (task.getId() != null) persistResult("任务状态",()->{TikTokTaskRouter.normalizeTask(task);tasks.updateVideoTags(task);});
                persistResult("采集日志",()->logs.insertRunLog(log));
            } finally {
                try { leases.release(lockKey, token); }
                finally { if (interrupted) Thread.currentThread().interrupt(); }
            }
        }
    }

    private void persistResult(String action,Runnable write) {
        try { write.run(); }
        catch (RuntimeException error) { LOG.log(Level.WARNING,"TikTok 保存"+action+"失败，继续收尾",error); }
    }

    private static String targetKey(String target,String options){return options!=null && options.contains("地址")?TikTokLocationIdentity.key(target):TikTokIdentity.accountKey(target);}

    public void account(String serial, String username) {
        String key = DeviceLeaseService.key(serial);
        String token = leases.acquire(key);
        if (token == null) { LOG.info("TikTok 设备正被占用: " + serial); return; }
        try (AutoCloseable lease = leases.keepAlive(key, token)) {
            crawl(serial, username, "基本信息");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.log(Level.WARNING, "TikTok 账号采集失败: " + username, e);
        } finally { leases.release(key, token); }
    }
}
