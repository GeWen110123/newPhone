package com.phone.adb;

import com.phone.ScheduledTask;
import com.phone.module.domain.VideoTags;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokSchedulerTest {
    @Test void TikTokHasItsOwnDispatchClockWhileOtherScheduledWorkIsBlocked() throws Exception {
        var shared=Executors.newSingleThreadScheduledExecutor();var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var f=new Fixture()) {
            shared.execute(()->{started.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException error){Thread.currentThread().interrupt();}});
            assertTrue(started.await(2,TimeUnit.SECONDS));var ticked=new CountDownLatch(1);
            when(f.leases.isHeld(anyString())).thenAnswer(call->{assertEquals("tiktok-dispatch",Thread.currentThread().getName());ticked.countDown();return true;});
            f.scheduler.start();assertTrue(ticked.await(3,TimeUnit.SECONDS));assertEquals(1,release.getCount());
        }finally{release.countDown();shared.shutdownNow();}
    }
    @Test void TikTokDispatchesDuringDouyinCooldownAndDevicePause() {
        Map<String,Object> previous=new LinkedHashMap<>();
        for(String field:List.of("stateLoaded","blockedUntil","dailyKey"))previous.put(field,ReflectionTestUtils.getField(SearchGuard.class,field));
        Object pause=ReflectionTestUtils.getField(DeviceHealthGuard.class,"pausedUntil");
        try(var f=new Fixture()) {
            ReflectionTestUtils.setField(SearchGuard.class,"stateLoaded",true);ReflectionTestUtils.setField(SearchGuard.class,"dailyKey",LocalDate.now().toString());
            ReflectionTestUtils.setField(SearchGuard.class,"blockedUntil",System.currentTimeMillis()+60000);
            ReflectionTestUtils.setField(DeviceHealthGuard.class,"pausedUntil",System.currentTimeMillis()+60000);
            assertTrue(SearchGuard.isCoolingDown());assertTrue(DeviceHealthGuard.isPaused());
            var task=f.add(1,"0",0);f.scheduler.dispatch();assertEquals("1",task.getStatus());assertEquals(1,f.work.size());
            f.work.get(0).run();assertEquals("2",task.getStatus());assertTrue(f.tokens.isEmpty());
        }finally{previous.forEach((key,value)->ReflectionTestUtils.setField(SearchGuard.class,key,value));ReflectionTestUtils.setField(DeviceHealthGuard.class,"pausedUntil",pause);}
    }
    @Test void oneDeviceRunsOneTaskAndTheNextTaskCanStartAfterRelease() {
        try(var f=new Fixture()) {
            var first=f.add(1,"0",0);var next=f.add(2,"0",0);f.scheduler.dispatch();f.scheduler.dispatch();
            assertEquals(1,f.work.size());assertEquals("1",first.getStatus());assertEquals("0",next.getStatus());
            f.work.get(0).run();f.scheduler.dispatch();assertEquals("2",first.getStatus());assertEquals("1",next.getStatus());assertEquals(2,f.work.size());
        }
    }
    @Test void aRejectedSubmissionReturnsToPendingAndReleasesTheDeviceWithoutBurningARetry() {
        try(var f=new Fixture()) {
            var task=f.add(1,"0",4);doThrow(new RejectedExecutionException("full")).when(f.executor).submit(anyString(),any());
            f.scheduler.dispatch();assertEquals("0",task.getStatus());assertEquals(4,task.getRunNum());assertTrue(f.tokens.isEmpty());verifyNoInteractions(f.worker);
        }
    }
    @Test void anAbandonedWorkerCanRecoverButAnActiveLeaseIsNeverReset() {
        try(var f=new Fixture()) {
            var task=f.add(1,"1",2);String key=DeviceLeaseService.key(DeviceProfiles.tiktokSerial());f.tokens.put(key,"another-worker");
            f.scheduler.dispatch();assertEquals("1",task.getStatus());assertTrue(f.work.isEmpty());
            f.tokens.clear();f.scheduler.dispatch();assertEquals(1,f.work.size());assertEquals(3,task.getRunNum());
        }
    }
    @Test void aFirstSubmissionRejectedBeforeExecutionRestoresZeroRetriesForTheMapper() {
        try(var f=new Fixture()) {
            var task=f.add(1,"0",0);task.setRunNum(null);
            doThrow(new RejectedExecutionException("full")).when(f.executor).submit(anyString(),any());
            f.scheduler.dispatch();assertEquals("0",task.getStatus());assertEquals(0,task.getRunNum());assertTrue(f.tokens.isEmpty());
        }
    }
    @Test void exhaustedTasksDoNotBlockTheNextEligibleTask() {
        try(var f=new Fixture()) {
            var exhausted=f.add(1,"0",30);var eligible=f.add(2,"0",0);f.scheduler.dispatch();
            assertEquals("3",exhausted.getStatus());assertEquals("1",eligible.getStatus());assertEquals(1,f.work.size());
        }
    }
    @Test void twoBackendSchedulersStillCannotAcquireTheSameDeviceTogether() throws Exception {
        try(var f=new Fixture();var second=f.newScheduler()) {
            f.add(1,"0",0);var barrier=new CyclicBarrier(2);
            when(f.leases.isHeld(anyString())).thenReturn(false);
            doAnswer(call->{barrier.await(3,TimeUnit.SECONDS);return f.tokens.putIfAbsent(call.getArgument(0),"winner")==null?"winner":null;}).when(f.leases).acquire(anyString());
            var threads=Executors.newFixedThreadPool(2);
            try{var first=threads.submit(f.scheduler::dispatch);var other=threads.submit(second::dispatch);first.get(5,TimeUnit.SECONDS);other.get(5,TimeUnit.SECONDS);}
            finally{threads.shutdownNow();}
            assertEquals(1,f.work.size());assertEquals(1,f.tokens.size());
        }
    }
    @Test void theOriginalSchedulerDoesNotRecoverOrDispatchTikTokTasks() {
        var scheduled=new ScheduledTask();var tasks=mock(IVideoTagsService.class);var redis=mock(RedisTemplate.class);
        var tk=new VideoTags();tk.setId(1L);tk.setDevId(DeviceProfiles.tiktokSerial());tk.setStatus("1");
        var dy=new VideoTags();dy.setId(2L);dy.setDevId("emulator-5554");dy.setStatus("1");
        when(tasks.selectVideoTagsList(any())).thenReturn(List.of(tk,dy));when(redis.hasKey(any())).thenReturn(false);
        ReflectionTestUtils.setField(scheduled,"videoTagsService",tasks);ReflectionTestUtils.setField(scheduled,"redisTemplate",redis);
        ReflectionTestUtils.invokeMethod(scheduled,"recoverAbnormalTasks");
        assertEquals("1",tk.getStatus());assertEquals("0",dy.getStatus());verify(tasks,times(1)).updateVideoTags(dy);
        assertEquals(false,ReflectionTestUtils.invokeMethod(scheduled,"includesDevice",tk));
    }
    static class Fixture implements AutoCloseable {
        final IVideoTagsService tasks=mock(IVideoTagsService.class);final IRunLogService logs=mock(IRunLogService.class);
        final DeviceLeaseService leases=mock(DeviceLeaseService.class);final TikTokTaskService worker=mock(TikTokTaskService.class);
        final CollectionTaskExecutor executor=mock(CollectionTaskExecutor.class);
        final Map<Long,VideoTags> rows=new LinkedHashMap<>();final Map<String,String> tokens=new ConcurrentHashMap<>();final List<Runnable> work=new CopyOnWriteArrayList<>();
        final TikTokTaskScheduler scheduler;
        Fixture() {
            when(tasks.selectVideoTagsList(any())).thenAnswer(call->new ArrayList<>(rows.values()));
            when(tasks.selectVideoTagsListASC(any())).thenAnswer(call->rows.values().stream().filter(row->"0".equals(row.getStatus())).toList());
            when(tasks.selectVideoTagsById(anyLong())).thenAnswer(call->rows.get(call.getArgument(0)));when(tasks.updateVideoTags(any())).thenReturn(1);
            when(leases.isHeld(anyString())).thenAnswer(call->tokens.containsKey(call.getArgument(0)));
            when(leases.acquire(anyString())).thenAnswer(call->tokens.putIfAbsent(call.getArgument(0),"token")==null?"token":null);
            doAnswer(call->{tokens.remove(call.getArgument(0),call.getArgument(1));return null;}).when(leases).release(anyString(),anyString());
            doAnswer(call->{work.add(call.getArgument(1));return null;}).when(executor).submit(anyString(),any());
            doAnswer(call->{VideoTags task=call.getArgument(2);task.setStatus("2");leases.release(call.getArgument(3),call.getArgument(4));return null;})
                    .when(worker).execute(anyString(),anyString(),any(),anyString(),anyString());
            scheduler=newScheduler();
        }
        VideoTags add(long id,String status,long runs){var row=new VideoTags();row.setId(id);row.setDevId(DeviceProfiles.tiktokSerial());row.setDouyinId("user"+id);row.setTags("视频");row.setStatus(status);row.setRunNum(runs);rows.put(id,row);return row;}
        TikTokTaskScheduler newScheduler(){return new TikTokTaskScheduler(tasks,logs,leases,worker,executor,60000);}
        public void close(){scheduler.close();}
    }
}
