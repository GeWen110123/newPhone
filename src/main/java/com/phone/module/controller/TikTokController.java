package com.phone.module.controller;

import com.phone.adb.*;
import com.phone.common.core.domain.AjaxResult;
import com.phone.module.domain.VideoTags;
import org.springframework.web.bind.annotation.*;

/** 也可通过原任务页面选择蓝叠设备；此入口提供专用 TikTok 默认设备。 */
@RestController
@RequestMapping("/module/tiktok")
public class TikTokController {
    private final VideoTagsController tasks;

    public TikTokController(VideoTagsController tasks) { this.tasks = tasks; }

    @PostMapping("/tasks")
    public AjaxResult submit(@RequestBody VideoTags task) {
        if (task.getDevId() == null || task.getDevId().isBlank()) task.setDevId(DeviceProfiles.tiktokSerial());
        if (!DeviceProfiles.isTikTok(task.getDevId())) return AjaxResult.error("请选择 TikTok 设备");
        if (task.getTags() == null || task.getTags().isBlank()) task.setTags("基本信息,视频,评论,前六条");
        return tasks.add(task);
    }

    @GetMapping("/status")
    public AjaxResult status() throws Exception {
        String serial = DeviceProfiles.tiktokSerial();
        return AjaxResult.success(java.util.Map.of("serial", serial, "appPackage", DeviceProfiles.appPackage(serial),
                "online", AndroidCollector.current().isOnline(serial),
                "appiumUrl", AndroidCollector.setting("TIKTOK_APPIUM_URL", "http://127.0.0.1:4727/wd/hub")));
    }
}
