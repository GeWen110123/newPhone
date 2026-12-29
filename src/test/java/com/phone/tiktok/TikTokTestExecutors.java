package com.phone.adb;

import com.phone.module.service.CollectionTaskExecutor;

final class TikTokTestExecutors {
    private TikTokTestExecutors() { }
    static CollectionTaskExecutor direct(){return new CollectionTaskExecutor(Runnable::run,Runnable::run);}
}
