package com.phone.module.service;

import com.alibaba.fastjson.JSON;
import com.phone.adb.*;
import com.phone.module.domain.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.*;
import java.util.*;

/** Opt-in single-task acceptance run through the same async dispatch entry used by the scheduler. */
@Component
@ConditionalOnProperty(prefix="tiktok", name="single-task-id")
public class TikTokSingleTaskRunner implements ApplicationRunner {
    private final long taskId;
    private final boolean clean, exit;
    private final IVideoTagsService tasks;
    private final IRunLogService logs;
    private final DouyinVideoService dispatcher;
    private final DeviceLeaseService leases;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ConfigurableApplicationContext context;

    public TikTokSingleTaskRunner(@Value("${tiktok.single-task-id}") long taskId,
            @Value("${tiktok.single-task-clean:false}") boolean clean, @Value("${tiktok.single-task-exit:true}") boolean exit,
            IVideoTagsService tasks, IRunLogService logs, DouyinVideoService dispatcher, DeviceLeaseService leases,
            JdbcTemplate jdbc, PlatformTransactionManager manager, ConfigurableApplicationContext context) {
        this.taskId=taskId; this.clean=clean; this.exit=exit; this.tasks=tasks; this.logs=logs; this.dispatcher=dispatcher;
        this.leases=leases; this.jdbc=jdbc; this.transaction=new TransactionTemplate(manager); this.context=context;
    }
    @Override public void run(ApplicationArguments args) throws Exception {
        VideoTags task=tasks.selectVideoTagsById(taskId);
        if(task==null || !DeviceProfiles.isTikTok(task.getDevId())) throw new IllegalArgumentException("请选择已有 TikTok 人员任务");
        String device=task.getDevId(), user=TikTokIdentity.username(task.getDouyinId()), key=TikTokIdentity.accountKey(user);
        String leaseKey=DeviceLeaseService.key(device), token=leases.acquire(leaseKey);
        if(token==null) throw new IllegalStateException("TikTok 设备正在被其他任务占用: "+device);
        boolean handedOff=false;
        Path directory=Path.of(DouyinPathUtils.resolve("tiktok","videosDir","runs",Long.toString(System.currentTimeMillis())));
        Files.createDirectories(directory);
        try {
            Map<String,Object> before=snapshot(key,device);
            Files.writeString(directory.resolve("before.json"),JSON.toJSONString(before,true));
            if(clean) transaction.executeWithoutResult(status -> {
                jdbc.update("delete c from comment c join video v on cast(c.uid as binary)=cast(v.uid as binary) where v.douyin_id=? and v.dev_id=? and c.user_douyin=?",key,device,key);
                jdbc.update("delete from video where douyin_id=? and dev_id=?",key,device);
                jdbc.update("delete from account where douyin_id=? and dev_id=?",key,device);
            });
            task.setDouyinId(key); task.setRunNum(1L); task.setStatus("1");
            if(task.getTaskId()==null) task.setTaskId(3L);
            if(tasks.updateVideoTags(task)!=1) throw new IllegalStateException("TikTok 任务状态更新失败");
            RunLog log=new RunLog(); log.setDevId(device); log.setDouyinId(key); log.setType("启动抖音获取数据");
            log.setRuningDetail("启动抖音获取"+key+"数据，单项验收复用正常派发入口，task="+taskId); logs.insertRunLog(log);
            System.out.printf("[tiktok-single-task] START id=%d device=%s user=%s clean=%s output=%s%n",taskId,device,key,clean,directory);
            dispatcher.asyncCrawlTask(device,key,task,leaseKey,token); handedOff=true;
            while("1".equals(tasks.selectVideoTagsById(taskId).getStatus())) Thread.sleep(2000);
            for(int attempt=0;attempt<50 && leases.renew(leaseKey,token);attempt++) Thread.sleep(200);
            Map<String,Object> after=snapshot(key,device);
            Files.writeString(directory.resolve("after.json"),JSON.toJSONString(after,true));
            VideoTags finalTask=tasks.selectVideoTagsById(taskId);
            Files.writeString(directory.resolve("task.json"),JSON.toJSONString(finalTask,true));
            System.out.printf("[tiktok-single-task] FINISHED id=%d status=%s output=%s%n",taskId,finalTask.getStatus(),directory);
            if(!"2".equals(finalTask.getStatus())) throw new IllegalStateException("TikTok 任务未完成，状态="+finalTask.getStatus()+"，详情见 "+directory);
        } finally {
            if(!handedOff) leases.release(leaseKey,token);
            if(exit) context.close();
        }
    }
    private Map<String,Object> snapshot(String key,String device) {
        return Map.of("task",jdbc.queryForList("select * from video_tags where id=?",taskId),
                "accounts",jdbc.queryForList("select * from account where douyin_id=? and dev_id=?",key,device),
                "videos",jdbc.queryForList("select * from video where douyin_id=? and dev_id=? order by video_index",key,device),
                "comments",jdbc.queryForList("select c.* from comment c join video v on cast(c.uid as binary)=cast(v.uid as binary) where v.douyin_id=? and v.dev_id=? order by c.id",key,device));
    }
}
