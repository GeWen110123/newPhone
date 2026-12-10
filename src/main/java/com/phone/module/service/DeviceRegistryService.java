package com.phone.module.service;

import com.phone.adb.AdbDeviceScanner;
import com.phone.adb.DeviceProfiles;
import com.phone.common.utils.DateUtils;
import com.phone.module.domain.Device;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备登记：把 {@code adb devices} 里挂着的设备落进 {@code device} 表。
 *
 * <p>以前设备列表只有手工/历史数据，新接一台模拟器得直接改库。接入蓝叠后需要
 * 「扫描 → 勾选 → 登记」的入口，登记的同时把该设备的目标应用包名（抖音 / TikTok）
 * 写进 {@link DeviceProfiles}，采集端建会话时才能按设备选对包名。</p>
 *
 * <p>局域网设备（序列号形如 {@code 192.168.0.27:5555}）在登记前会先尝试 {@code adb connect}，
 * 否则刚填进来的网络模拟器永远是 offline，登记必然被拒。</p>
 */
@Service
public class DeviceRegistryService {
    @Autowired
    private IDeviceService deviceService;

    /** 扫描结果行：既包含设备画像，也包含「是否已登记」。 */
    public record Discovered(
            String serial,
            String state,
            boolean online,
            String model,
            String androidVersion,
            String kernelVersion,
            String storageUsage,
            String appPackage,
            String appName,
            boolean registered,
            Long deviceId,
            String deviceName) {
    }

    /** 扫描当前 ADB 上挂着的全部设备（含离线/未授权），并标记登记状态。 */
    public List<Discovered> discover() {
        Map<String, Device> registered = new LinkedHashMap<>();
        for (Device device : deviceService.selectDeviceList(new Device())) {
            if (device.getDeviceCode() != null) {
                registered.put(device.getDeviceCode().trim(), device);
            }
        }
        List<Discovered> result = new ArrayList<>();
        for (AdbDeviceScanner.Entry entry : AdbDeviceScanner.list()) {
            AdbDeviceScanner.Profile profile = AdbDeviceScanner.describe(entry.serial());
            Device existing = registered.get(entry.serial());
            result.add(new Discovered(
                    profile.serial(),
                    profile.state(),
                    profile.online(),
                    blankToNull(profile.model()) != null ? profile.model() : existing == null ? null : existing.getModel(),
                    profile.androidVersion(),
                    profile.kernelVersion(),
                    profile.storageUsage(),
                    profile.collectablePackage(),
                    profile.appName(),
                    existing != null,
                    existing == null ? null : existing.getId(),
                    existing == null ? null : existing.getDeviceName()));
        }
        return result;
    }

    /**
     * 登记（或刷新）一台设备。
     *
     * <p>设备离线时拒绝登记：此时探测不到型号和已装应用，写进去只会是一条空记录，
     * 采集时还得再排查一遍。已登记的设备重新登记走更新，不会产生重复行。</p>
     */
    public Device register(String deviceCode, String deviceName) {
        if (deviceCode == null || deviceCode.isBlank()) {
            throw new IllegalArgumentException("设备码不能为空");
        }
        String serial = deviceCode.trim();
        // 网络设备（IP:端口）先尝试连一下，连不上再按离线拒绝，报错信息里带上 connect 结果。
        if (serial.matches("(?:\\d{1,3}\\.){3}\\d{1,3}:\\d{1,5}")) {
            AdbDeviceScanner.connect(serial);
        }
        AdbDeviceScanner.Profile profile = AdbDeviceScanner.describe(serial);
        if (!profile.online()) {
            throw new IllegalStateException("设备 " + serial + " 当前未连接（" + profile.state()
                    + "），请先启动模拟器并在 adb devices 里确认状态为 device");
        }

        Device query = new Device();
        query.setDeviceCode(serial);
        List<Device> existing = deviceService.selectDeviceList(query);
        Device device = existing.isEmpty() ? new Device() : existing.get(0);
        boolean created = existing.isEmpty();

        if (created) {
            device.setDeviceCode(serial);
            device.setCreateTime(DateUtils.getNowDate());
        }
        String name = deviceName == null ? "" : deviceName.trim();
        if (!name.isEmpty()) device.setDeviceName(name);
        else if (created || device.getDeviceName() == null || device.getDeviceName().isBlank()) {
            device.setDeviceName(defaultName(serial, profile));
        }
        if (profile.model() != null) device.setModel(profile.model());
        if (profile.androidVersion() != null) device.setSystemVersion(profile.androidVersion());
        if (profile.kernelVersion() != null) device.setKernelVersion(profile.kernelVersion());
        if (profile.storageUsage() != null) device.setStorageUsage(profile.storageUsage());
        // 探测到可采集应用才覆盖包名；识别不到时保留旧值，避免一次探测失败就把蓝叠改回抖音。
        if (profile.collectablePackage() != null) device.setAppPackage(profile.collectablePackage());
        device.setStatus("1");
        device.setLastOnlineTime(DateUtils.getNowDate());

        if (created) deviceService.insertDevice(device);
        else deviceService.updateDevice(device);

        // 包名同步给采集端：没有可采集应用时清掉旧登记，避免沿用上一次的错误包名。
        DeviceProfiles.register(serial, profile.collectablePackage());
        return device;
    }

    /**
     * 启动时把库里登记过的包名载入 {@link DeviceProfiles}。
     *
     * <p>包名必须跨重启生效：后端重启后若只剩全局默认（抖音），蓝叠上的 TikTok 任务会在
     * 建会话阶段直接用错包名。数据库不可用时只记日志，不影响服务启动。</p>
     */
    @PostConstruct
    public void loadRegisteredProfiles() {
        try {
            for (Device device : deviceService.selectDeviceList(new Device())) {
                if (device.getDeviceCode() == null) continue;
                String appPackage = device.getAppPackage();
                if (appPackage != null && !appPackage.isBlank()) {
                    DeviceProfiles.register(device.getDeviceCode(), appPackage);
                }
            }
        } catch (Exception e) {
            java.util.logging.Logger.getLogger(DeviceRegistryService.class.getName()).warning(
                    "载入设备包名失败（采集会回落到默认包名）: " + e.getMessage());
        }
    }

    /** 设备默认展示名：型号优先，取不到就用序列号；局域网设备带上地址便于区分。 */
    private String defaultName(String serial, AdbDeviceScanner.Profile profile) {
        String model = profile.model();
        if (model != null && !model.isBlank()) {
            if (serial.matches("(?:\\d{1,3}\\.){3}\\d{1,3}:\\d{1,5}")) return model + "（" + serial + "）";
            return model;
        }
        return "设备 " + serial;
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
