package com.phone.adb;

import java.nio.file.*;

/** Read-only smoke check for the TikTok shell accessibility transport. */
public final class TikTokAdbProbe {
    public static void main(String[] args) throws Exception {
        try (var device = new TikTokDevice.Adb(DeviceProfiles.tiktokSerial())) {
            for (int i = 0; i < 3; i++) {
                long started = System.nanoTime();
                String xml = device.source();
                Files.writeString(Path.of(args[0] + "-" + i + ".xml"), xml);
                System.out.printf("source=%d ms=%d nodes=%d%n", i, (System.nanoTime()-started)/1000000, new TikTokUi(xml).nodes().size());
                Thread.sleep(500);
            }
        }
    }
}
