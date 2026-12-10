package com.phone.module.service;

import com.phone.adb.AdbDeviceScanner;
import com.phone.adb.DeviceProfiles;
import com.phone.module.domain.Device;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.util.*;
import java.util.logging.Logger;

/** 补齐现有设备发现/登记入口，登记信息与采集端使用相同包名。 */
@Service
public class DeviceRegistryService {
    private final IDeviceService devices;

    public DeviceRegistryService(IDeviceService devices) { this.devices = devices; }

    @PostConstruct
    public void loadProfiles() {
        try {
            for (Device device : devices.selectDeviceList(new Device())) {
                if (device.getAppPackage() != null && !device.getAppPackage().isBlank()) {
                    DeviceProfiles.register(device.getDeviceCode(), device.getAppPackage());
                }
            }
        } catch (RuntimeException e) {
            Logger.getLogger(getClass().getName()).warning("设备配置暂不可读，保留默认设备路由: " + e.getMessage());
        }
    }

    public List<Map<String, Object>> discover() {
        List<Device> registered = devices.selectDeviceList(new Device());
        List<Map<String, Object>> found = new ArrayList<>();
        AdbDeviceScanner.states().forEach((serial, state) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("deviceCode", serial);
            item.put("state", state);
            item.put("registered", registered.stream().anyMatch(d -> serial.equals(d.getDeviceCode())));
            item.put("appPackage", DeviceProfiles.appPackage(serial));
            found.add(item);
        });
        return found;
    }

    public synchronized Device register(String serial, String name) {
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("设备码不能为空");
        serial = serial.trim();
        if (serial.contains(":")) AdbDeviceScanner.connect(serial);
        if (!"device".equals(AdbDeviceScanner.states().get(serial))) {
            throw new IllegalStateException("设备未在线或未授权: " + serial);
        }
        String installed = AdbDeviceScanner.shell(serial, "pm", "list", "packages");
        Set<String> packages = new HashSet<>(installed.lines().map(String::trim).toList());
        String preferred = DeviceProfiles.appPackage(serial);
        String target = packages.contains("package:" + preferred) ? preferred
                : packages.contains("package:" + DeviceProfiles.DOUYIN) ? DeviceProfiles.DOUYIN
                : packages.contains("package:" + DeviceProfiles.TIKTOK) ? DeviceProfiles.TIKTOK
                : packages.contains("package:" + DeviceProfiles.TIKTOK_ASIA) ? DeviceProfiles.TIKTOK_ASIA : null;
        if (target == null) throw new IllegalStateException("设备未安装抖音或 TikTok");
        Device query = new Device();
        query.setDeviceCode(serial);
        List<Device> matches = devices.selectDeviceList(query);
        Device device = matches.isEmpty() ? new Device() : matches.get(0);
        device.setDeviceCode(serial);
        device.setDeviceName(name == null || name.isBlank() ? DeviceProfiles.displayName(target) + " " + serial : name.trim());
        device.setAppPackage(target);
        device.setModel(AdbDeviceScanner.shell(serial, "getprop", "ro.product.model"));
        device.setSystemVersion(AdbDeviceScanner.shell(serial, "getprop", "ro.build.version.release"));
        device.setStatus("1");
        device.setLastOnlineTime(new Date());
        int affected = matches.isEmpty() ? devices.insertDevice(device) : devices.updateDevice(device);
        if (affected != 1) throw new IllegalStateException("设备登记写入失败");
        DeviceProfiles.register(serial, target);
        return device;
    }
}
