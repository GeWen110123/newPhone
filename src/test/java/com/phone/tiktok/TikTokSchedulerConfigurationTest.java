package com.phone.adb;

import com.phone.module.service.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.*;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokSchedulerConfigurationTest {
    @ParameterizedTest @CsvSource({"true,-,true","false,-,false","false,true,true","true,false,false"})
    void TikTokCanBeEnabledOrDisabledIndependentlyOfTheOriginalScheduler(String shared,String override,boolean expected) {
        try(var context=new AnnotationConfigApplicationContext()) {
            var environment=new MockEnvironment().withProperty("phone.scheduler-enabled",shared);
            if(!override.equals("-"))environment.withProperty("tiktok.scheduler-enabled",override);
            context.setEnvironment(environment);context.register(Beans.class);context.refresh();
            assertEquals(expected,context.getBeansOfType(TikTokTaskScheduler.class).size()==1);
        }
    }
    @Configuration @Import(TikTokTaskScheduler.class)
    static class Beans {
        @Bean IVideoTagsService tasks(){return mock(IVideoTagsService.class);}
        @Bean IRunLogService logs(){return mock(IRunLogService.class);}
        @Bean DeviceLeaseService leases(){return mock(DeviceLeaseService.class);}
        @Bean TikTokTaskService worker(){return mock(TikTokTaskService.class);}
        @Bean CollectionTaskExecutor executor(){return TikTokTestExecutors.direct();}
    }
}
