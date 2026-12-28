package com.phone.framework.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.concurrent.ThreadPoolExecutor;

/** Collection workers never borrow the other platform's threads or run on a caller. */
@Configuration
public class CollectionExecutorConfig {
    @Bean("douyinCollectionExecutor")
    public ThreadPoolTaskExecutor douyin(@Value("${douyin.collection-threads:50}") int threads) {
        return executor("douyin-collection-",threads);
    }
    @Bean("tiktokCollectionExecutor")
    public ThreadPoolTaskExecutor tiktok(@Value("${tiktok.collection-threads:1}") int threads) {
        return executor("tiktok-collection-",threads);
    }
    private ThreadPoolTaskExecutor executor(String prefix,int threads) {
        if(threads<1)throw new IllegalArgumentException("采集线程数必须大于零");
        var executor=new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);executor.setMaxPoolSize(threads);
        // Device leases are already acquired at dispatch: never let them expire in a queue.
        executor.setQueueCapacity(0);executor.setThreadNamePrefix(prefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        return executor;
    }
}
