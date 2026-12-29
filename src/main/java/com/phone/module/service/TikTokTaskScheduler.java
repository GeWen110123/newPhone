package com.phone.module.service;

import com.phone.adb.DeviceProfiles;
import com.phone.module.domain.RunLog;
import com.phone.module.domain.VideoTags;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.*;

/** Separate dispatch clock; Douyin cooldowns and maintenance cannot stop TikTok dispatch. */
@Component
@ConditionalOnExpression("${tiktok.scheduler-enabled:${phone.scheduler-enabled:false}}")
public class TikTokTaskScheduler implements AutoCloseable {
    private static final Logger LOG=Logger.getLogger(TikTokTaskScheduler.class.getName());
    private final IVideoTagsService tasks;
    private final IRunLogService logs;
    private final DeviceLeaseService leases;
    private final TikTokTaskService worker;
    private final CollectionTaskExecutor executor;
    private final long interval;
    private final AtomicBoolean started=new AtomicBoolean(),dispatching=new AtomicBoolean();
    private final ScheduledExecutorService clock=Executors.newSingleThreadScheduledExecutor(work->{
        Thread thread=new Thread(work,"tiktok-dispatch");thread.setDaemon(true);return thread;
    });
    public TikTokTaskScheduler(IVideoTagsService tasks,IRunLogService logs,DeviceLeaseService leases,
            TikTokTaskService worker,CollectionTaskExecutor executor,
            @Value("${tiktok.scheduler-interval-ms:60000}") long interval) {
        if(interval<1)throw new IllegalArgumentException("TikTok 调度间隔必须大于零");
        this.tasks=tasks;this.logs=logs;this.leases=leases;this.worker=worker;this.executor=executor;this.interval=interval;
    }
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if(started.compareAndSet(false,true))clock.scheduleWithFixedDelay(this::tick,1000,interval,TimeUnit.MILLISECONDS);
    }
    private void tick() {
        try{dispatch();}catch(RuntimeException error){LOG.log(Level.WARNING,"TikTok 调度失败，下一轮重试",error);}
    }
    public void dispatch() {
        if(!dispatching.compareAndSet(false,true))return;
        try {
            String serial=DeviceProfiles.tiktokSerial(),key=DeviceLeaseService.key(serial);
            if(leases.isHeld(key))return;
            recover(serial);
            VideoTags query=new VideoTags();query.setDevId(serial);query.setStatus("0");
            List<VideoTags> pending=tasks.selectVideoTagsListASC(query);
            for(VideoTags candidate:pending) {
                if(!serial.equals(candidate.getDevId()) || !"0".equals(candidate.getStatus()))continue;
                String token=leases.acquire(key);if(token==null)return;
                boolean handedOff=false;VideoTags task=null;Long previousRun=null;
                try {
                    task=tasks.selectVideoTagsById(candidate.getId());
                    if(task==null || !serial.equals(task.getDevId()) || !"0".equals(task.getStatus()))continue;
                    if(task.getRunNum()!=null && task.getRunNum()>=30){task.setStatus("3");tasks.updateVideoTags(task);continue;}
                    TikTokTaskRouter.normalizeTask(task);previousRun=task.getRunNum();
                    task.setStatus("1");task.setRunNum(previousRun==null?1:previousRun+1);
                    if(task.getTaskId()==null)task.setTaskId(3L);
                    if(tasks.updateVideoTags(task)!=1)throw new IllegalStateException("TikTok 任务开始状态写入失败");
                    RunLog log=new RunLog();log.setDevId(serial);log.setDouyinId(task.getDouyinId());log.setType("启动TikTok获取数据");
                    log.setRuningDetail("启动TikTok获取"+task.getDouyinId()+"数据");logs.insertRunLog(log);
                    VideoTags active=task;
                    executor.submit(serial,()->worker.execute(serial,active.getDouyinId(),active,key,token));
                    handedOff=true;return;
                }catch(RuntimeException error) {
                    if(task!=null && "1".equals(task.getStatus())) {
                        task.setStatus("0");task.setRunNum(previousRun==null?0L:previousRun);
                        try{tasks.updateVideoTags(task);}catch(RuntimeException restore){error.addSuppressed(restore);}
                    }
                    LOG.log(Level.WARNING,"TikTok 派发失败，保留排队任务",error);return;
                }finally{if(!handedOff)leases.release(key,token);}
            }
        }finally{dispatching.set(false);}
    }
    private void recover(String serial) {
        VideoTags query=new VideoTags();query.setDevId(serial);
        long retryBefore=System.currentTimeMillis()-TimeUnit.MINUTES.toMillis(5);
        for(VideoTags task:tasks.selectVideoTagsList(query)) {
            if(!serial.equals(task.getDevId()))continue;
            boolean exhausted=task.getRunNum()!=null && task.getRunNum()>=30;
            if("1".equals(task.getStatus()) && !leases.isHeld(DeviceLeaseService.key(serial))) {
                task.setStatus(exhausted?"3":"0");tasks.updateVideoTags(task);
            }else if("3".equals(task.getStatus()) && !exhausted
                    && (task.getUpdateTime()==null || task.getUpdateTime().getTime()<=retryBefore)) {
                task.setStatus("0");tasks.updateVideoTags(task);
            }
        }
    }
    @Override @PreDestroy public void close(){clock.shutdownNow();}
}
