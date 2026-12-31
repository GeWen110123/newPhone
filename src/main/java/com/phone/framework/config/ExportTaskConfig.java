package com.phone.framework.config;

import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class ExportTaskConfig {
    @Bean("dataExportExecutor")
    public ThreadPoolTaskExecutor dataExportExecutor() {
        var executor=new ThreadPoolTaskExecutor();executor.setCorePoolSize(1);executor.setMaxPoolSize(1);
        executor.setQueueCapacity(64);executor.setThreadNamePrefix("data-export-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());return executor;
    }
}
