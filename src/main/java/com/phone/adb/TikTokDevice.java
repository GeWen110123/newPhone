package com.phone.adb;

import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.OutputType;
import java.nio.file.*;
import java.util.UUID;
import java.util.Base64;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/** 可替换设备传输层，离线测试仍执行完整 TikTok 业务流程。 */
interface TikTokDevice extends AutoCloseable {
    String source();
    String currentPackage();
    void activate(String appPackage);
    String shell(String... arguments);
    byte[] screenshot();
    default String resolveShareLink(String text) throws Exception { throw new UnsupportedOperationException("设备传输未实现分享链接解析"); }
    default String holdSeekStart() throws Exception { return null; }
    default void releaseSeek() throws Exception { }
    default String profileHtml(String username) throws Exception { throw new UnsupportedOperationException("设备传输未实现主页统计读取"); }
    default Boolean scrollProfileGrid(boolean forward) throws Exception { return null; }
    int width();
    int height();
    default void resetUi() { }
    @Override void close();

    /** One shell accessibility connection per task; no Appium server or APK installation. */
    final class Adb implements TikTokDevice {
        private final String serial;
        private final int width, height;
        private Process uiProcess;
        private BufferedWriter uiInput;
        private BlockingQueue<String> uiLines;
        private Path uiErrors;
        private String uiToken;
        Adb(String serial) {
            if (!DeviceProfiles.isTikTok(serial)) throw new IllegalArgumentException("设备不是 TikTok");
            this.serial = serial;
            Matcher size = Pattern.compile("(\\d+)x(\\d+)").matcher(shell("wm", "size"));
            if (!size.find()) throw new IllegalStateException("无法读取 TikTok 设备分辨率");
            width = Integer.parseInt(size.group(1)); height = Integer.parseInt(size.group(2));
            installHelper();
        }
        private void installHelper() {
            Path file = null; Process process = null;
            try (var resource = TikTokDevice.class.getResourceAsStream("/tiktok/tiktok-ui-dump.jar")) {
                if (resource == null) throw new IllegalStateException("TikTok 页面读取组件缺失，请运行 scripts/tiktok/Build-UiDump.ps1");
                file = Files.createTempFile("tiktok-ui-helper-", ".jar"); Files.copy(resource, file, StandardCopyOption.REPLACE_EXISTING);
                process = AndroidCollector.current().adb("-s", serial, "push", file.toString(), "/data/local/tmp/phone-tiktok-ui-v1.jar")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IllegalStateException("TikTok 页面读取组件推送失败");
            } catch (Exception error) { throw new IllegalStateException("TikTok ADB 读取组件初始化失败", error); }
            finally {
                if (process != null && process.isAlive()) process.destroyForcibly();
                if (file != null) try { Files.deleteIfExists(file); } catch (Exception ignored) { }
            }
        }
        public synchronized String source() {
            RuntimeException failure = null;
            int restarts = 0;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            for (int attempt = 0; attempt < 12 && System.nanoTime() < deadline; attempt++) {
                try {
                    if (uiProcess == null || !uiProcess.isAlive()) startUi();
                    uiInput.write("SOURCE\n"); uiInput.flush();
                    String response = response("TIKTOK_UI_XML:");
                    String xml = new String(Base64.getDecoder().decode(response.substring("TIKTOK_UI_XML:".length())), StandardCharsets.UTF_8);
                    if (!xml.contains("<hierarchy") || !xml.contains("</hierarchy>")) throw new IllegalStateException("TikTok ADB 页面树不完整");
                    return xml;
                } catch (Exception error) {
                    failure = new IllegalStateException("TikTok 页面读取组件异常", error);
                    boolean startingWindow = error.getMessage() != null && error.getMessage().contains("No active accessibility root");
                    closeUi();
                    if (!startingWindow) restarts++;
                    if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                    if (Thread.currentThread().isInterrupted()) throw failure;
                    if (restarts >= 3) break;
                    try { Thread.sleep(Math.min(2000, (attempt + 1) * 500L)); }
                    catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); throw new IllegalStateException("TikTok 页面读取已取消", cancelled); }
                }
            }
            throw new IllegalStateException("TikTok ADB 页面读取失败", failure);
        }
        private void startUi() throws Exception {
            closeUi();
            uiToken = "--stream:" + UUID.randomUUID().toString().replace("-", "");
            uiErrors = Files.createTempFile("tiktok-ui-", ".log");
            uiProcess = AndroidCollector.current().adb("-s", serial, "shell", "-T", "env", "CLASSPATH=/data/local/tmp/phone-tiktok-ui-v1.jar",
                    "app_process", "/system/bin", "com.phone.tiktok.UiDump", uiToken).redirectError(uiErrors.toFile()).start();
            uiInput = new BufferedWriter(new OutputStreamWriter(uiProcess.getOutputStream(), StandardCharsets.UTF_8));
            BlockingQueue<String> lines = new LinkedBlockingQueue<>(); uiLines = lines;
            InputStream stream = uiProcess.getInputStream();
            Thread reader = new Thread(() -> {
                try (BufferedReader input = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line; while ((line = input.readLine()) != null) lines.offer(line);
                } catch (IOException ignored) { }
                finally { lines.offer("TIKTOK_UI_ERROR:connection_closed"); }
            }, "tiktok-ui-reader"); reader.setDaemon(true); reader.start();
            response("TIKTOK_UI_READY");
        }
        private String response(String prefix) throws Exception {
            return response(prefix,15);
        }
        private String response(String prefix,int seconds) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                String line = uiLines.poll(Math.max(1, deadline-System.nanoTime()), TimeUnit.NANOSECONDS);
                if (line == null) break;
                if (line.startsWith(prefix)) return line;
                if (line.startsWith("TIKTOK_UI_ERROR:")) throw new IOException(line);
                if (line.startsWith("TIKTOK_LINK_ERROR:")) throw new IOException(new String(Base64.getDecoder().decode(line.substring(18)),StandardCharsets.UTF_8));
                if (line.startsWith("TIKTOK_PROFILE_ERROR:")) throw new IOException(new String(Base64.getDecoder().decode(line.substring(21)),StandardCharsets.UTF_8));
            }
            throw new IOException("TikTok 页面读取超时");
        }
        @Override public synchronized String resolveShareLink(String text) throws Exception {
            if(uiProcess==null || !uiProcess.isAlive())startUi();
            uiInput.write("RESOLVE_LINK:"+Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8))+"\n");uiInput.flush();
            String answer=response("TIKTOK_LINK:",35);
            return new String(Base64.getDecoder().decode(answer.substring(12)),StandardCharsets.UTF_8);
        }
        @Override public synchronized String holdSeekStart() throws Exception {
            if(uiProcess==null || !uiProcess.isAlive())startUi();
            uiInput.write("SEEK_HOLD\n");uiInput.flush();
            String result=response("TIKTOK_SEEK_HELD:");
            return new String(Base64.getDecoder().decode(result.substring(17)),StandardCharsets.UTF_8);
        }
        @Override public synchronized void releaseSeek() throws Exception {
            if(uiProcess==null || !uiProcess.isAlive())return;
            uiInput.write("SEEK_RELEASE\n");uiInput.flush();response("TIKTOK_SEEK_RELEASED");
        }
        @Override public synchronized String profileHtml(String username) throws Exception {
            username=TikTokIdentity.username(username);
            if(uiProcess==null || !uiProcess.isAlive())startUi();
            uiInput.write("PROFILE_HTML:"+username+"\n");uiInput.flush();
            return new String(Base64.getDecoder().decode(response("TIKTOK_PROFILE_HTML:",30).substring(20)),StandardCharsets.UTF_8);
        }
        @Override public synchronized Boolean scrollProfileGrid(boolean forward) throws Exception {
            if(uiProcess==null || !uiProcess.isAlive())startUi();
            uiInput.write(forward?"GRID_SCROLL_FORWARD\n":"GRID_SCROLL_BACKWARD\n");uiInput.flush();
            String value=response("TIKTOK_GRID_SCROLL:").substring(19);
            return "unsupported".equals(value)?null:Boolean.valueOf(value);
        }
        String profileHtmlStandalone(String username) throws Exception {
            String result=shell("env","CLASSPATH=/data/local/tmp/phone-tiktok-ui-v1.jar","app_process","/system/bin",
                    "com.phone.tiktok.UiDump","--profile-html",TikTokIdentity.username(username));
            for(String line:result.split("\\R")) {
                if(line.startsWith("TIKTOK_PROFILE_HTML:"))return new String(Base64.getDecoder().decode(line.substring(20)),StandardCharsets.UTF_8);
                if(line.startsWith("TIKTOK_PROFILE_ERROR:"))throw new IOException(new String(Base64.getDecoder().decode(line.substring(21)),StandardCharsets.UTF_8));
            }
            throw new IOException("设备未返回主页统计数据");
        }
        String resolveShareLinkStandalone(String text) throws Exception {
            String result=shell("env","CLASSPATH=/data/local/tmp/phone-tiktok-ui-v1.jar","app_process","/system/bin",
                    "com.phone.tiktok.UiDump","--resolve-link",Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
            for(String line:result.split("\\R")) {
                if(line.startsWith("TIKTOK_LINK:"))return new String(Base64.getDecoder().decode(line.substring(12)),StandardCharsets.UTF_8);
                if(line.startsWith("TIKTOK_LINK_ERROR:"))throw new IOException(new String(Base64.getDecoder().decode(line.substring(18)),StandardCharsets.UTF_8));
            }
            throw new IOException("设备未返回分享链接解析结果");
        }
        private void closeUi() {
            if (uiProcess != null) {
                try { if (uiInput != null) { uiInput.write("QUIT\n"); uiInput.flush(); uiInput.close(); } } catch (IOException ignored) { }
                try { if (!uiProcess.waitFor(2, TimeUnit.SECONDS)) uiProcess.destroyForcibly(); }
                catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); uiProcess.destroyForcibly(); }
                if (uiToken != null) try { shell("pkill", "-f", uiToken.substring(2)); } catch (RuntimeException ignored) { }
            }
            uiProcess = null; uiInput = null; uiLines = null; uiToken = null;
            if (uiErrors != null) try { Files.deleteIfExists(uiErrors); } catch (IOException ignored) { }
            uiErrors = null;
        }
        public String currentPackage() {
            String windows = shell("dumpsys", "window", "windows");
            Matcher focus = Pattern.compile("mCurrentFocus=.*? ([A-Za-z0-9_.]+)/").matcher(windows);
            if (focus.find()) return focus.group(1);
            Matcher activity = Pattern.compile("mResumedActivity:.*? ([A-Za-z0-9_.]+)/").matcher(shell("dumpsys", "activity", "activities"));
            return activity.find() ? activity.group(1) : "";
        }
        public void activate(String appPackage) {
            String result = shell("am", "start", "-n", appPackage + "/" + AndroidCollector.setting("TIKTOK_APP_ACTIVITY", "com.ss.android.ugc.aweme.splash.SplashActivity"));
            if (result.contains("Error") || result.contains("Exception")) throw new IllegalStateException("TikTok 启动失败");
        }
        public String shell(String... args) { return AdbDeviceScanner.shell(serial, args); }
        public byte[] screenshot() {
            Path file = null; Process process = null;
            try {
                file = Files.createTempFile("tiktok-screen-", ".png");
                process = AndroidCollector.current().adb("-s", serial, "exec-out", "screencap", "-p")
                        .redirectOutput(file.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IllegalStateException("TikTok ADB 截图失败");
                return Files.readAllBytes(file);
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IllegalStateException("TikTok 截图失败", e);
            } finally {
                if (process != null && process.isAlive()) process.destroyForcibly();
                if (file != null) try { Files.deleteIfExists(file); } catch (Exception ignored) { }
            }
        }
        public int width() { return width; }
        public int height() { return height; }
        public synchronized void resetUi() { closeUi(); }
        public synchronized void close() { closeUi(); }
    }

    final class Appium implements TikTokDevice {
        private final AndroidDriver<MobileElement> driver;
        private final String serial;
        Appium(AndroidDriver<MobileElement> driver, String serial) { this.driver = driver; this.serial = serial; }
        public String source() { return driver.getPageSource(); }
        public String currentPackage() { return driver.getCurrentPackage(); }
        public void activate(String appPackage) {
            String activity = AndroidCollector.setting("TIKTOK_APP_ACTIVITY", "com.ss.android.ugc.aweme.splash.SplashActivity");
            String result = shell("am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                    "-n", appPackage + "/" + activity);
            if (result.contains("Error") || result.contains("Exception")) throw new IllegalStateException("TikTok 启动失败: " + result);
        }
        public String shell(String... arguments) { return AdbDeviceScanner.shell(serial, arguments); }
        @Override public String resolveShareLink(String text) throws Exception {
            // Standalone helper never attaches UiAutomation, preserving the Appium session.
            try(var device=new Adb(serial)) {return device.resolveShareLinkStandalone(text);}
        }
        @Override public String profileHtml(String username) throws Exception {try(var device=new Adb(serial)){return device.profileHtmlStandalone(username);}}
        public byte[] screenshot() { return driver.getScreenshotAs(OutputType.BYTES); }
        public int width() { return driver.manage().window().getSize().width; }
        public int height() { return driver.manage().window().getSize().height; }
        public void close() { driver.quit(); }
    }
}
