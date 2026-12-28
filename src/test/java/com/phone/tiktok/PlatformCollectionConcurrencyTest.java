package com.phone.adb;

import com.phone.framework.config.*;
import com.phone.module.domain.VideoTags;
import com.phone.module.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.aop.interceptor.SimpleAsyncUncaughtExceptionHandler;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlatformCollectionConcurrencyTest {
    @ParameterizedTest @ValueSource(booleans={true,false})
    void bothEntryPointsRunWhileTheSharedPoolIsBusyAndEitherCanFinishFirst(boolean tiktokFirst) throws Exception {
        var config=new CollectionExecutorConfig();var dy=config.douyin(1);var tk=config.tiktok(1);var shared=config.douyin(1);
        dy.initialize();tk.initialize();shared.initialize();
        var dyStart=new CountDownLatch(1);var tkStart=new CountDownLatch(1);var sharedStart=new CountDownLatch(1);
        var dyRelease=new CountDownLatch(1);var tkRelease=new CountDownLatch(1);var sharedRelease=new CountDownLatch(1);
        var dyDone=new CountDownLatch(1);var tkDone=new CountDownLatch(1);
        var dyThread=new AtomicReference<String>();var tkThread=new AtomicReference<String>();
        try {
            shared.execute(()->{sharedStart.countDown();await(sharedRelease);});assertTrue(sharedStart.await(2,TimeUnit.SECONDS));
            var executor=new CollectionTaskExecutor(dy,tk);var leases=mock(DeviceLeaseService.class);
            when(leases.keepAlive(anyString(),anyString())).thenReturn(()->{});
            doAnswer(call->{dyDone.countDown();return null;}).when(leases).release("dy-key","dy-token");
            var original=spy(new DouyinVideoService());
            ReflectionTestUtils.setField(original,"collectionExecutor",executor);ReflectionTestUtils.setField(original,"deviceLeases",leases);
            ReflectionTestUtils.setField(original,"videoTagsService",mock(IVideoTagsService.class));ReflectionTestUtils.setField(original,"runLogService",mock(IRunLogService.class));
            doAnswer(call->{dyThread.set(Thread.currentThread().getName());dyStart.countDown();await(dyRelease);return new CrawlBatch(List.of());})
                    .when(original).crawlSingleAccount(anyString(),anyString(),anyString(),any());
            var worker=mock(TikTokTaskService.class);
            doAnswer(call->{tkThread.set(Thread.currentThread().getName());tkStart.countDown();try{await(tkRelease);}finally{tkDone.countDown();}return null;})
                    .when(worker).execute(anyString(),anyString(),any(),anyString(),anyString());
            var factory=new AspectJProxyFactory(original);
            factory.setProxyTargetClass(true);
            factory.addAdvisor(new AsyncAnnotationAdvisor(shared,new SimpleAsyncUncaughtExceptionHandler()));
            factory.addAspect(new TikTokTaskRouter(worker,executor));
            DouyinVideoService proxy=factory.getProxy();
            var dyTask=new VideoTags();dyTask.setTags("视频");var tkTask=new VideoTags();tkTask.setTags("视频");
            proxy.asyncCrawlTask("emulator-5554","dy.user",dyTask,"dy-key","dy-token");
            proxy.asyncCrawlTask(DeviceProfiles.tiktokSerial(),"tk.user",tkTask,"tk-key","tk-token");
            assertTrue(dyStart.await(3,TimeUnit.SECONDS));assertTrue(tkStart.await(3,TimeUnit.SECONDS));
            assertTrue(dyThread.get().startsWith("douyin-collection-"));assertTrue(tkThread.get().startsWith("tiktok-collection-"));
            if(tiktokFirst){tkRelease.countDown();assertTrue(tkDone.await(3,TimeUnit.SECONDS));assertEquals(1,dyDone.getCount());}
            else{dyRelease.countDown();assertTrue(dyDone.await(3,TimeUnit.SECONDS));assertEquals(1,tkDone.getCount());}
            dyRelease.countDown();tkRelease.countDown();assertTrue(dyDone.await(3,TimeUnit.SECONDS));assertTrue(tkDone.await(3,TimeUnit.SECONDS));
            verify(original,times(1)).crawlSingleAccount(eq("emulator-5554"),eq("dy.user"),anyString(),any());
        }finally{dyRelease.countDown();tkRelease.countDown();sharedRelease.countDown();dy.destroy();tk.destroy();shared.destroy();}
    }
    @Test void aFullTikTokPoolRejectsImmediatelyWithoutBorrowingTheCallerOrDouyinThread() throws Exception {
        var config=new CollectionExecutorConfig();var dy=config.douyin(1);var tk=config.tiktok(1);dy.initialize();tk.initialize();
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);var other=new CountDownLatch(1);
        try {
            var executor=new CollectionTaskExecutor(dy,tk);executor.submit(DeviceProfiles.tiktokSerial(),()->{started.countDown();await(release);});
            assertTrue(started.await(2,TimeUnit.SECONDS));
            assertThrows(RejectedExecutionException.class,()->executor.submit(DeviceProfiles.tiktokSerial(),()->fail("Must not execute on caller")));
            executor.submit("emulator-5554",other::countDown);assertTrue(other.await(2,TimeUnit.SECONDS));
        }finally{release.countDown();dy.destroy();tk.destroy();}
    }
    @Test void manualProfileRequestsUseTheirOwnPlatformPool() throws Exception {
        var config=new CollectionExecutorConfig();var dy=config.douyin(1);var tk=config.tiktok(1);dy.initialize();tk.initialize();
        try {
            var executor=new CollectionTaskExecutor(dy,tk);var leases=mock(DeviceLeaseService.class);var done=new CountDownLatch(2);
            when(leases.acquire(anyString())).thenAnswer(call->{assertTrue(Thread.currentThread().getName().startsWith("douyin-collection-"));done.countDown();return null;});
            var original=new DouyinTaskService();ReflectionTestUtils.setField(original,"collectionExecutor",executor);ReflectionTestUtils.setField(original,"deviceLeases",leases);
            var worker=mock(TikTokTaskService.class);
            doAnswer(call->{assertTrue(Thread.currentThread().getName().startsWith("tiktok-collection-"));done.countDown();return null;}).when(worker).account(anyString(),anyString());
            var factory=new AspectJProxyFactory(original);factory.addAspect(new TikTokTaskRouter(worker,executor));DouyinTaskService proxy=factory.getProxy();
            proxy.runTask("emulator-5554","dy.user");proxy.runTask(DeviceProfiles.tiktokSerial(),"tk.user");
            assertTrue(done.await(3,TimeUnit.SECONDS));
        }finally{dy.destroy();tk.destroy();}
    }
    @Test void addingPlatformPoolsPreservesTheDefaultExecutorForOtherAsyncServices() throws Exception {
        try(var context=new AnnotationConfigApplicationContext(DefaultAsyncConfig.class)) {
            assertSame(context.getBean("threadPoolTaskExecutor"),context.getBean("taskExecutor"));
            String name=context.getBean(DefaultAsyncProbe.class).thread().get(3,TimeUnit.SECONDS);
            assertTrue(name.startsWith("threadPoolTaskExecutor-"),name);
            assertNotSame(context.getBean("douyinCollectionExecutor"),context.getBean("tiktokCollectionExecutor"));
        }
    }
    @Configuration @EnableAsync @Import({ThreadPoolConfig.class,CollectionExecutorConfig.class,CollectionTaskExecutor.class})
    static class DefaultAsyncConfig {@Bean DefaultAsyncProbe probe(){return new DefaultAsyncProbe();}}
    static class DefaultAsyncProbe {@Async public CompletableFuture<String> thread(){return CompletableFuture.completedFuture(Thread.currentThread().getName());}}
    private static void await(CountDownLatch latch) {
        try{if(!latch.await(10,TimeUnit.SECONDS))throw new AssertionError("Worker was not released");}
        catch(InterruptedException error){Thread.currentThread().interrupt();throw new AssertionError(error);}
    }
}
