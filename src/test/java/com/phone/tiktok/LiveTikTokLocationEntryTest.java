package com.phone.adb;

import com.alibaba.fastjson.JSON;
import com.phone.common.config.RuoYiConfig;
import com.phone.framework.config.RedisConfig;
import com.phone.module.service.DeviceLeaseService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.time.Duration;
import java.io.UncheckedIOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 显式开启才浏览实机，先取得共享设备租约；结果仅写本地，不写业务数据库。 */
@EnabledIfEnvironmentVariable(named="TIKTOK_LOCATION_LIVE_TEST",matches="true")
class LiveTikTokLocationEntryTest {
    @Test void opensThePlaceFromATopVideoAndKeepsLocalEvidence() throws Exception {
        String serial=DeviceProfiles.tiktokSerial();
        var yaml=new YamlPropertiesFactoryBean();yaml.setResources(new ClassPathResource("application.yml"));
        var environment=new StandardEnvironment();
        environment.getPropertySources().addLast(new PropertiesPropertySource("project",yaml.getObject()));
        var connection=new RedisStandaloneConfiguration(environment.getRequiredProperty("spring.redis.host"),environment.getProperty("spring.redis.port",Integer.class,6379));
        connection.setDatabase(environment.getProperty("spring.redis.database",Integer.class,0));
        String password=environment.getProperty("spring.redis.password");if(password!=null && !password.isBlank())connection.setPassword(password);
        var client=LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(5)).build();
        var factory=new LettuceConnectionFactory(connection,client);factory.afterPropertiesSet();
        String token=null,key=DeviceLeaseService.key(serial);
        DeviceLeaseService leases=new DeviceLeaseService(new RedisConfig().redisTemplate(factory));
        Object previous=ReflectionTestUtils.getField(RuoYiConfig.class,"profile");
        Path output=Path.of("target/tiktok-location-top-live",Long.toString(System.currentTimeMillis())).toAbsolutePath();
        Files.createDirectories(output);System.out.println("LOCATION_LIVE_OUTPUT="+output);
        try {
            token=leases.acquire(key);
            if(token==null)Files.writeString(output.resolve("busy.txt"),"设备正在被其他采集任务占用，未执行页面操作");
            assumeTrue(token!=null,"设备正被采集任务占用，未操作模拟器");
            new RuoYiConfig().setProfile(output.toString());
            try(var lease=leases.keepAlive(key,token);var progress=TikTokProgress.listen(update->{
                    try {Files.writeString(output.resolve("progress.log"),update.detail()+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);}
                    catch(java.io.IOException error){throw new UncheckedIOException(error);}
                });var device=new TikTokDevice.Adb(serial);
                var crawler=new TikTokCrawler(device,serial,output.resolve("tiktok"))) {
                Files.writeString(output.resolve("initial.xml"),device.source());
                Files.write(output.resolve("initial.png"),device.screenshot());
                if("probe".equals(AndroidCollector.setting("TIKTOK_LOCATION_LIVE_MODE","open")))return;
                String target=AndroidCollector.setting("TIKTOK_LOCATION_LIVE_QUERY","SENSO-JI");
                if(Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_LOCATION_LIVE_FORCE_SEARCH","false"))) {
                    crawler.beginSearch(TikTokLocationIdentity.query(target));
                    Files.writeString(output.resolve("top-search.xml"),device.source());
                    Files.write(output.resolve("top-search.png"),device.screenshot());
                }
                java.util.Map<String,Object> profile;
                try {profile=new TikTokLocationCrawler(crawler,device,serial,output.resolve("tiktok")).open(target);}
                catch(Exception error) {
                    try {Files.writeString(output.resolve("failure.xml"),device.source());Files.write(output.resolve("failure.png"),device.screenshot());}
                    catch(Exception captureError){error.addSuppressed(captureError);}
                    throw error;
                }
                Files.writeString(output.resolve("profile.json"),JSON.toJSONString(profile,true));
                Files.writeString(output.resolve("detail.xml"),device.source());
                Files.write(output.resolve("detail.png"),device.screenshot());
                assertTrue(TikTokLocationIdentity.matches(profile.get("address").toString(),target));
                if(Boolean.parseBoolean(AndroidCollector.setting("TIKTOK_LOCATION_LIVE_FORCE_SEARCH","false"))) {
                    assertEquals("top_video_location",profile.get("location_entry_source"));
                    assertTrue(((Number)profile.get("top_candidates_checked")).intValue()>0);
                }
                System.out.println("LOCATION_LIVE_PROFILE="+JSON.toJSONString(profile));
                if("sections".equals(AndroidCollector.setting("TIKTOK_LOCATION_LIVE_MODE","open"))) {
                    for(int i=0;i<6;i++) {
                        String source=device.source();Files.writeString(output.resolve("section-"+i+".xml"),source);
                        Files.write(output.resolve("section-"+i+".png"),device.screenshot());
                        if(!TikTokLocationUi.posts(new TikTokUi(source)).isEmpty())break;
                        crawler.shell("input","swipe","540","1630","540","650","650");Thread.sleep(700);
                    }
                }
                if("reviews-posts".equals(AndroidCollector.setting("TIKTOK_LOCATION_LIVE_MODE","open"))) {
                    var location=new TikTokLocationCrawler(crawler,device,serial,output.resolve("tiktok"));
                    String previousLimit=System.getProperty("TIKTOK_LOCATION_REVIEW_LIMIT");
                    try {
                        // The live smoke check samples at most two reviews; normal collection is unlimited.
                        System.setProperty("TIKTOK_LOCATION_REVIEW_LIMIT","2");location.collectReviews(target,profile);
                    } finally {if(previousLimit==null)System.clearProperty("TIKTOK_LOCATION_REVIEW_LIMIT");else System.setProperty("TIKTOK_LOCATION_REVIEW_LIMIT",previousLimit);}
                    Files.writeString(output.resolve("reviews-state.json"),JSON.toJSONString(profile,true));
                    Files.writeString(output.resolve("returned-address.xml"),device.source());
                    System.out.println("LOCATION_REVIEW_ROWS="+((java.util.List<?>)profile.get("comments")).size());
                    System.out.println("LOCATION_REVIEW_END="+profile.get("reviews_end_reason"));
                    try {assertTrue(location.enterPosts(target));}
                    catch(Exception error) {
                        Files.writeString(output.resolve("posts-failure.xml"),device.source());
                        Files.write(output.resolve("posts-failure.png"),device.screenshot());throw error;
                    }
                    String post=device.source();Files.writeString(output.resolve("posts-first.xml"),post);
                    Files.write(output.resolve("posts-first.png"),device.screenshot());
                    assertTrue(new TikTokUi(post).videoPage());System.out.println("LOCATION_POSTS_PLAYER=true");
                }
            }
        } finally {
            ReflectionTestUtils.setField(RuoYiConfig.class,"profile",previous);
            if(token!=null)leases.release(key,token);
            factory.destroy();
        }
    }
}
