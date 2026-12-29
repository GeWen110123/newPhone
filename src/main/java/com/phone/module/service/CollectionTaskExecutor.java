package com.phone.module.service;

import com.phone.adb.DeviceProfiles;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import java.util.concurrent.Executor;

@Component
public class CollectionTaskExecutor {
    private final Executor douyin,tiktok;
    public CollectionTaskExecutor(@Qualifier("douyinCollectionExecutor") Executor douyin,
                                  @Qualifier("tiktokCollectionExecutor") Executor tiktok) {
        this.douyin=douyin;this.tiktok=tiktok;
    }
    public void submit(String serial,Runnable work) {
        (DeviceProfiles.isTikTok(serial)?tiktok:douyin).execute(work);
    }
}
