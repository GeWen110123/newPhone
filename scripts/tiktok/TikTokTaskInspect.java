import com.alibaba.fastjson.JSON;
import java.util.*;
public class TikTokTaskInspect {
    public static void main(String[] args) throws Exception {
        TikTokSnapshotImport.main(new String[]{args[0],args[1],"192.168.0.27:5555","--check"});
        var jdbc = TikTokSnapshotImport.jdbc;
        if (args.length == 3 && "--reset-comments".equals(args[2])) {
            var existing = jdbc.queryForList("select c.* from comment c join video v on cast(c.uid as binary)=cast(v.uid as binary) where v.dev_id=? and v.douyin_id=? and c.user_douyin=?",
                    "192.168.0.27:5555", "tiktok:yua_mikami", "tiktok:yua_mikami");
            java.nio.file.Files.writeString(TikTokSnapshotImport.report.resolve("comments-before-reset.json"), JSON.toJSONString(existing, true));
            int removed = jdbc.update("delete c from comment c join video v on cast(c.uid as binary)=cast(v.uid as binary) where v.dev_id=? and v.douyin_id=? and c.user_douyin=?",
                    "192.168.0.27:5555", "tiktok:yua_mikami", "tiktok:yua_mikami");
            System.out.println("TIKTOK_COMMENTS_RESET=" + removed);
        }
        if (args.length == 3 && "--prune-pending".equals(args[2])) {
            var pending = jdbc.queryForList("select * from comment where user_douyin=? and uid like 'tiktok:%' and (user_uid is null or user_uid='')", "tiktok:yua_mikami");
            java.nio.file.Files.writeString(TikTokSnapshotImport.report.resolve("pending-before.json"), JSON.toJSONString(pending, true));
            int removed = jdbc.update("delete c from comment c join video v on cast(c.uid as binary)=cast(v.uid as binary) where v.dev_id=? and c.user_douyin=? and v.douyin_id=? and (c.user_uid is null or c.user_uid='')",
                    "192.168.0.27:5555", "tiktok:yua_mikami", "tiktok:yua_mikami");
            System.out.println("PENDING_COMMENT_ROWS_REMOVED=" + removed);
        }
        if (args.length == 3 && "--cancel".equals(args[2])) {
            var yaml = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
            yaml.setResources(new org.springframework.core.io.FileSystemResource(java.nio.file.Path.of(args[0], "src/main/resources/application.yml")));
            var environment = new org.springframework.core.env.StandardEnvironment();
            environment.getPropertySources().addLast(new org.springframework.core.env.PropertiesPropertySource("project", yaml.getObject()));
            var config = new org.springframework.data.redis.connection.RedisStandaloneConfiguration(environment.getRequiredProperty("spring.redis.host"),
                    environment.getProperty("spring.redis.port", Integer.class, 6379));
            config.setDatabase(environment.getProperty("spring.redis.database", Integer.class, 0));
            String password = environment.getProperty("spring.redis.password");
            if (password != null && !password.isBlank()) config.setPassword(password);
            var factory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(config); factory.afterPropertiesSet();
            try {
                var redis = new com.phone.framework.config.RedisConfig().redisTemplate(factory);
                String leaseKey = com.phone.module.service.DeviceLeaseService.key("192.168.0.27:5555");
                Object token = redis.opsForValue().get(leaseKey);
                if (token instanceof String value) new com.phone.module.service.DeviceLeaseService(redis).release(leaseKey, value);
                System.out.println("TIKTOK_DEVICE_CANCEL_REQUESTED");
            } finally { factory.destroy(); }
        }
        List<Map<String,Object>> summaries=new ArrayList<>();
        new com.phone.common.config.RuoYiConfig().setProfile(TikTokSnapshotImport.root.toString());
        for(var row:jdbc.queryForList("select id,uid,video_index,dev_id,video_path,json_string from video where douyin_id=? and dev_id=? order by video_index", "tiktok:yua_mikami","192.168.0.27:5555")) {
            var data=JSON.parseObject(Objects.toString(row.get("json_string"),"{}"));
            var summary=new LinkedHashMap<String,Object>(row);summary.remove("json_string");
            summary.put("comments",jdbc.queryForObject("select count(*) from comment where uid=?",Integer.class,row.get("uid")));
            summary.put("profiles",jdbc.queryForObject("select count(*) from comment where uid=? and user_uid is not null and user_uid<>''",Integer.class,row.get("uid")));
            summary.put("commentPassFinished",data.getBooleanValue("comment_collection_finished"));
            summary.put("allComments",data.getBooleanValue("comments_complete"));summary.put("stopReason",data.getString("comments_end_reason"));
            var video=new com.phone.module.domain.Video();video.setUid(Objects.toString(row.get("uid")));video.setVideoPath((String)row.get("video_path"));video.setJsonString(data.toJSONString());
            summary.put("recordingVerified",com.phone.adb.TikTokRecordingIntegrity.complete(video));
            summaries.add(summary);
        }
        // Explicitly requested early stop for this acceptance run only; never used by the scheduler.
        if(args.length==3 && "--finish-stopped-task".equals(args[2])) {
            var task=jdbc.queryForMap("select * from video_tags where id=5558");
            if(!"192.168.0.27:5555".equals(task.get("dev_id")) || !"tiktok:yua_mikami".equals(task.get("douyin_id"))
                    || "1".equals(Objects.toString(task.get("status"))) || summaries.size()!=3
                    || summaries.stream().anyMatch(row->!Boolean.TRUE.equals(row.get("recordingVerified")) || !Boolean.TRUE.equals(row.get("commentPassFinished"))))
                throw new IllegalStateException("Expected an idle three-video acceptance task with saved final results");
            java.nio.file.Files.writeString(TikTokSnapshotImport.report.resolve("task-before-user-completion.json"),JSON.toJSONString(task,true));
            var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
            tx.executeWithoutResult(status->{
                int changed=jdbc.update("update video_tags set status='2' where id=5558 and dev_id=? and douyin_id=? and status <=> ?",
                        "192.168.0.27:5555","tiktok:yua_mikami",task.get("status"));
                if(changed!=1) throw new IllegalStateException("Task changed concurrently; completion rolled back");
                jdbc.update("insert into run_log(dev_id,douyinId,type,runing_detail,create_time) values(?,?,?,?,now())",
                        "192.168.0.27:5555","tiktok:yua_mikami","TikTok采集结束",
                        "task=5558 按用户要求停止测试采集，状态设为已完成；保留本次实际3条视频及已经获取的评论，未继续采集第4至6条，未补采已结束视频。评论完整性仍按实际结果标记。");
            });
            System.out.println("USER_REQUESTED_TASK_COMPLETED=5558 videos=3");
        }
        var result=Map.of(
                "videoSummary",summaries,
                "task5558",jdbc.queryForList("select * from video_tags where id=?",5558),
                "targetTasks",jdbc.queryForList("select * from video_tags where dev_id=? and douyin_id=? order by id desc limit 10","192.168.0.27:5555","tiktok:yua_mikami"),
                "recentLogs",jdbc.queryForList("select * from run_log where dev_id=? and (douyinId=? or userId=?) order by id desc limit 5","192.168.0.27:5555","tiktok:yua_mikami","tiktok:yua_mikami")
        );
        System.out.println(JSON.toJSONString(result,true));
        if(args.length==3 && "--verify-latest".equals(args[2])) {
            if(summaries.size()!=6 || summaries.stream().anyMatch(row->!Boolean.TRUE.equals(row.get("recordingVerified")) || !Boolean.TRUE.equals(row.get("commentPassFinished")))
                    || !"2".equals(jdbc.queryForObject("select status from video_tags where id=5558",String.class))) throw new IllegalStateException("Latest six-video task has not finished");
            java.nio.file.Files.writeString(TikTokSnapshotImport.report.resolve("latest-verification.json"),JSON.toJSONString(result,true));
            System.out.println("LATEST_SIX_VERIFIED report="+TikTokSnapshotImport.report);
        }
    }
}
