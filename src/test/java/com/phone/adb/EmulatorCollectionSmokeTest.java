package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.module.domain.Video;
import com.phone.module.mapper.VideoMapper;
import com.phone.module.service.DouyinTaskService;
import com.phone.module.service.impl.VideoServiceImpl;
import io.appium.java_client.MobileElement;
import io.appium.java_client.android.AndroidDriver;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.By;
import org.openqa.selenium.Dimension;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.WebDriver;
import org.springframework.test.util.ReflectionTestUtils;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EmulatorCollectionSmokeTest {
    private static final String SERIAL = "emulator-5668";
    private static final String VIDEO = "synthetic-video-001";
    private static final String AUTHOR = "synthetic-author";
    @TempDir Path output;

    @Test void isolatedDeviceRoutingUsesTheSamePortForAppiumAndAdb() {
        String previousPort = System.getProperty("ADB_SERVER_PORT");
        try {
            System.setProperty("ADB_SERVER_PORT", "5068");
            var connection = new AndroidCollector(List.of("F:/D3 SDK/adb.exe", "-P", "5068"));
            assertEquals(List.of("F:/D3 SDK/adb.exe", "-P", "5068", "-s", SERIAL, "get-state"),
                    connection.adb("-s", SERIAL, "get-state").command());
            var caps = connection.capabilities(SERIAL);
            assertEquals(5068, caps.getCapability("adbPort"));
            assertEquals(SERIAL, caps.getCapability("udid"));
            assertEquals(true, caps.getCapability("noReset"));
            assertEquals(true, caps.getCapability("suppressKillServer"));
        } finally {
            if (previousPort == null) System.clearProperty("ADB_SERVER_PORT");
            else System.setProperty("ADB_SERVER_PORT", previousPort);
        }
    }

    @Test void collectsThreeSyntheticCommentsCheckpointsAndUpsertsVideo() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var c = db.getConnection(); var stmt = c.createStatement()) {
            stmt.execute("create table video(id bigint auto_increment primary key,uid varchar(80),address varchar(80),"
                    + "douyin_id varchar(80),content text,video_index bigint,dev_id varchar(80),create_time timestamp,"
                    + "video_path varchar(255),image_path varchar(255),json_string text,json_path varchar(1000))");
            var config = new Configuration(new Environment("smoke", new JdbcTransactionFactory(), db));
            config.getTypeAliasRegistry().registerAlias("Video", Video.class);
            try (var input = getClass().getResourceAsStream("/mapper/module/VideoMapper.xml")) {
                new XMLMapperBuilder(input, config, "VideoMapper.xml", config.getSqlFragments()).parse();
            }
            var factory = new SqlSessionFactoryBuilder().build(config);
            var driver = fixtureDriver();
            var tasks = mock(DouyinTaskService.class);
            var fetcher = new VideoCommentsFetcher(driver, tasks, null, null, null);
            var appConfig = com.phone.common.config.RuoYiConfig.class;
            Object original = ReflectionTestUtils.getField(appConfig, "profile");
            ReflectionTestUtils.setField(appConfig, "profile", output.toString());
            try {
                for (int round = 1; round <= 2; round++) {
                    var captured = fetcher.fetchAllComments("1", AUTHOR, VIDEO, SERIAL, 0, output.toString(), "3");
                    assertEquals(true, captured.get("complete"));
                    Path checkpoint = Path.of((String) captured.get("json_path"));
                    var json = JSON.parseObject(Files.readString(checkpoint));
                    assertTrue(json.getBooleanValue("complete"));
                    assertEquals(3, json.getJSONArray("comments").size());
                    try (var session = factory.openSession(true)) {
                        var storage = new VideoServiceImpl();
                        ReflectionTestUtils.setField(storage, "videoMapper", session.getMapper(VideoMapper.class));
                        var saver = new AccountInfoFetcherVoid(driver, storage, null, tasks, null, null, null);
                        Map<String, Object> data = new HashMap<>(captured);
                        data.putAll(Map.of("uid", VIDEO, "video_index", 1, "comments_requested", true,
                                "comments_complete", true, "comments_count", "3"));
                        saver.saveSingleVideo(data, SERIAL, AUTHOR);
                    }
                    try (var session = factory.openSession()) {
                        var mapper = session.getMapper(VideoMapper.class);
                        Video saved = mapper.selectVideoByUId(VIDEO);
                        assertEquals(SERIAL, saved.getDevId());
                        assertEquals("/profile/" + checkpoint.getFileName(), saved.getJsonPath());
                        assertEquals(1, mapper.selectVideoList(new Video()).size());
                        var stored = JSON.parseArray(saved.getContent());
                        assertEquals(List.of("模拟评论甲", "模拟评论乙", "模拟评论丙"), stored.stream()
                                .map(x -> ((com.alibaba.fastjson.JSONObject) x).getString("text")).toList());
                        assertTrue(AccountInfoFetcherVoid.hasRequiredVideoData(saved, "评论"));
                        System.out.printf("[synthetic] round=%d device=%s video=%s checkpoint=%d rows=1 comments=%d complete=true%n",
                                round, SERIAL, VIDEO, json.getJSONArray("comments").size(), stored.size());
                    }
                }
            } finally {
                ReflectionTestUtils.setField(appConfig, "profile", original);
            }
        }
    }

    /** Only the Android UI transport is replaced; collection uses the production selectors. */
    @SuppressWarnings("unchecked")
    private AndroidDriver<MobileElement> fixtureDriver() throws Exception {
        var xml = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        var video = xml.parse(new InputSource(new StringReader("<hierarchy><node content-desc='评论 3'/></hierarchy>")));
        String first = comment("测试甲", "模拟评论甲", "11-18");
        var panel = xml.parse(new InputSource(new StringReader("<hierarchy><android.widget.TextView "
                + "resource-id='com.ss.android.ugc.aweme:id/e4l' text='评论 3'/>"
                + first + comment("测试乙", "模拟评论乙", "11-18") + first + comment("测试丙", "模拟评论丙", "11-17")
                + "</hierarchy>")));
        var open = new AtomicBoolean();
        AndroidDriver<MobileElement> driver = mock(AndroidDriver.class);
        WebDriver.Options options = mock(WebDriver.Options.class);
        WebDriver.Window window = mock(WebDriver.Window.class);
        when(driver.manage()).thenReturn(options);
        when(options.window()).thenReturn(window);
        when(window.getSize()).thenReturn(new Dimension(720, 1280));
        WebDriver.Navigation navigation = mock(WebDriver.Navigation.class);
        when(driver.navigate()).thenReturn(navigation);
        doAnswer(call -> { open.set(false); return null; }).when(navigation).back();
        when(driver.findElements(any(By.class))).thenAnswer(call ->
                elements(open.get() ? panel : video, call.getArgument(0), open));
        return driver;
    }

    private static String comment(String name, String text, String date) {
        return "<node resource-id='com.ss.android.ugc.aweme:id/flq'>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/title' text='" + name + "'/>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/content' text='" + text + "'/>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/e4t' text='" + date + "'/>"
                + "<node resource-id='com.ss.android.ugc.aweme:id/avatar'/></node>";
    }

    private static List<MobileElement> elements(Node context, By selector, AtomicBoolean open) throws Exception {
        String xpath = selector.toString().substring("By.xpath: ".length());
        var nodes = (NodeList) XPathFactory.newInstance().newXPath().evaluate(xpath, context, XPathConstants.NODESET);
        var result = new ArrayList<MobileElement>();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            MobileElement element = mock(MobileElement.class);
            var text = node.getAttributes().getNamedItem("text");
            when(element.getText()).thenReturn(text == null ? "" : text.getNodeValue());
            when(element.findElements(any(By.class))).thenAnswer(call -> elements(node, call.getArgument(0), open));
            when(element.findElement(any(By.class))).thenAnswer(call -> {
                var matches = elements(node, call.getArgument(0), open);
                if (matches.isEmpty()) throw new NoSuchElementException(call.getArgument(0).toString());
                return matches.get(0);
            });
            doAnswer(call -> { open.set(true); return null; }).when(element).click();
            result.add(element);
        }
        return result;
    }
}
