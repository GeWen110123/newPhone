package com.phone.module.service;

import com.phone.adb.*;
import com.phone.module.domain.VideoTags;
import com.phone.module.domain.RunLog;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.*;
import org.springframework.stereotype.Component;

import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 仅拦截 TikTok 设备；抖音请求原样 proceed，原有源代码无需改动。 */
@Aspect
@Component
public class TikTokTaskRouter {
    private final TikTokTaskService tiktok;
    private final CollectionTaskExecutor executor;

    public TikTokTaskRouter(TikTokTaskService tiktok,CollectionTaskExecutor executor) { this.tiktok = tiktok;this.executor=executor; }

    @Before("execution(* com.phone.module.service.IRunLogService+.insertRunLog(..)) && args(log)")
    public void platformLog(RunLog log) {
        if (!DeviceProfiles.isTikTok(log.getDevId())) return;
        log.setDouyinId(TikTokIdentity.unprefixed(log.getDouyinId()));
        log.setUserId(TikTokIdentity.unprefixed(log.getUserId()));
        if (log.getType() != null) log.setType(log.getType().replace("抖音", "TikTok"));
        if (log.getRuningDetail() != null) log.setRuningDetail(log.getRuningDetail().replace("抖音", "TikTok").replace("tiktok:place:", "").replace("tiktok:", ""));
    }

    @Around("execution(* com.phone.module.service.DouyinVideoService.asyncCrawlTask(..))")
    public Object routeTask(ProceedingJoinPoint invocation) throws Throwable {
        Object[] args = invocation.getArgs();
        String serial = (String) args[0];
        if (!DeviceProfiles.isTikTok(serial)) return invocation.proceed();
        executor.submit(serial,()->tiktok.execute(serial, (String) args[1], (VideoTags) args[2], (String) args[3], (String) args[4]));
        return null;
    }

    @Around("execution(* com.phone.module.service.DouyinVideoService.crawlSingleAccount(..))")
    public Object routeCrawl(ProceedingJoinPoint invocation) throws Throwable {
        Object[] args = invocation.getArgs();
        if (!DeviceProfiles.isTikTok((String) args[0])) return invocation.proceed();
        TikTokCrawler.Result result = tiktok.crawl((String) args[0], (String) args[1], (String) args[2]);
        return result.complete() ? result.videos() : new CrawlBatch(result.videos());
    }

    @Around("execution(* com.phone.module.service.DouyinTaskService.runTask(..))")
    public Object routeAccount(ProceedingJoinPoint invocation) throws Throwable {
        Object[] args = invocation.getArgs();
        if (!DeviceProfiles.isTikTok((String) args[0])) return invocation.proceed();
        executor.submit((String)args[0],()->tiktok.account((String) args[0], (String) args[1]));
        return null;
    }

    @Before("(execution(* com.phone.module.controller.VideoTagsController.add(..)) || execution(* com.phone.module.controller.VideoTagsController.edit(..))) && args(task)")
    public void namespaceNewTask(VideoTags task) {
        normalizeTask(task);
    }

    public static void normalizeTask(VideoTags task) {
        if (!DeviceProfiles.isTikTok(task.getDevId())) return;
        if(task.getUserId()!=null)task.setUserId(Stream.of(task.getUserId().split(",")).map(String::trim).map(TikTokIdentity::unprefixed).collect(Collectors.joining(",")));
        boolean location=task.getTags()!=null && task.getTags().contains("地址");
        if (task.getDouyinId() != null && !task.getDouyinId().isBlank()) task.setDouyinId(namespace(task.getDouyinId(),location));
        else if (task.getUserId() != null && !task.getUserId().isBlank()) task.setUserId(namespace(task.getUserId(),location));
    }

    private static String namespace(String input,boolean location) {
        return Stream.of(input.split(",")).map(String::trim).filter(s -> !s.isBlank())
                .map(value->location?TikTokLocationIdentity.key(value):TikTokIdentity.accountKey(value)).distinct().collect(Collectors.joining(","));
    }
}
