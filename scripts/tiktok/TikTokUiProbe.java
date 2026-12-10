import com.alibaba.fastjson.JSON;
import com.phone.adb.*;
import com.phone.common.config.RuoYiConfig;
import org.openqa.selenium.OutputType;
import org.w3c.dom.Element;
import java.nio.file.*;
import java.util.*;

/** Developer diagnostic: leaves one explicitly identified session open for UI probes (300s timeout). */
public class TikTokUiProbe {
    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]).toAbsolutePath(); Files.createDirectories(output);
        new RuoYiConfig().setProfile(output.toString());
        var driver = new TikTokCollector().connect(DeviceProfiles.tiktokSerial());
        try {
            var crawler = new TikTokCrawler(driver, DeviceProfiles.tiktokSerial());
            var profile = crawler.account("yua_mikami");
            Files.writeString(output.resolve("profile.json"), JSON.toJSONString(profile, true));
            var grid = TikTokCrawler.class.getDeclaredMethod("isGridCover", Element.class); grid.setAccessible(true);
            var tap = TikTokCrawler.class.getDeclaredMethod("tap", Element.class); tap.setAccessible(true);
            for (Element n : new TikTokUi(driver.getPageSource()).nodes()) {
                if ((boolean) grid.invoke(crawler, n)) { tap.invoke(crawler, n); break; }
            }
            Thread.sleep(1200);
            Files.writeString(output.resolve("initial.xml"), driver.getPageSource());
            Files.write(output.resolve("initial.png"), driver.getScreenshotAs(OutputType.BYTES));
            Files.writeString(output.resolve("session.json"), JSON.toJSONString(Map.of("sessionId", driver.getSessionId().toString(),
                    "serial", DeviceProfiles.tiktokSerial(), "width", driver.manage().window().getSize().width,
                    "height", driver.manage().window().getSize().height), true));
            System.out.println("PROBE_READY " + output);
        } catch (Throwable error) { driver.quit(); throw error; }
    }
}
