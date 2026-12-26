package com.phone.module.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.phone.adb.TikTokIdentity;
import com.phone.adb.TikTokRecordingIntegrity;
import com.phone.adb.TikTokLocationIdentity;
import com.phone.module.domain.AddressVideo;
import org.springframework.beans.factory.annotation.Autowired;
import com.phone.module.domain.Account;
import com.phone.module.domain.Video;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** 沿用账号/视频/评论业务表与原始 ID 格式，平台信息保存在元数据。 */
@Service
public class TikTokStorageService {
    private final IAccountService accounts;
    private final IVideoService videos;
    private final CommentArchiveService archive;
    private IAddressVideoService addressVideos;

    @Autowired public void setAddressVideoService(IAddressVideoService service){this.addressVideos=service;}

    public TikTokStorageService(IAccountService accounts, IVideoService videos, CommentArchiveService archive) {
        this.accounts = accounts; this.videos = videos; this.archive = archive;
    }

    public List<Video> videos(String username) {
        Video query = new Video();
        query.setDouyinId(TikTokIdentity.accountKey(username));
        return videos.selectVideoList(query);
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveAccount(String serial, String username, Map<String, Object> info) {
        if (!TikTokIdentity.username(username).equals(TikTokIdentity.username((String) info.get("id")))) {
            throw new IllegalArgumentException("TikTok 页面用户名与任务不一致");
        }
        String key = TikTokIdentity.accountKey(username);
        Map<String,Object> snapshot=new LinkedHashMap<>(info);snapshot.put("id",key);
        writeAccount(serial,key,snapshot,videos.countVideos(key));
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveLocation(String serial,String place,Map<String,Object> info) {
        if(!TikTokLocationIdentity.matches(String.valueOf(info.get("address")),place))throw new IllegalArgumentException("地点信息与目标不一致");
        String key=TikTokLocationIdentity.key(place);
        Map<String,Object> snapshot=new LinkedHashMap<>(info);
        snapshot.put("id",key);snapshot.put("nickname","");
        writeAccount(serial,key,snapshot,addressVideos.countAddressVideos(key));
    }

    private void writeAccount(String serial,String key,Map<String,Object> info,long count) {
        Account query = new Account(); query.setDouyinId(key);
        List<Account> previous = accounts.selectAccountList(query);
        for(Account existing:previous)requireOwned(existing.getDevId(),existing.getJsonString(),serial);
        Account account = new Account();
        account.setDouyinId(key); account.setDevId(serial);
        Map<String, Object> snapshot = TikTokIdentity.snapshot(info);
        snapshot.put("platform", "tiktok");
        snapshot.put("video_count",count);
        account.setJsonString(JSON.toJSONString(snapshot));
        account.setUpdateTime(new Date());
        int affected;
        if (previous.isEmpty()) {
            account.setCreateTime(new Date());
            affected = accounts.insertAccount(account);
        } else {
            account.setOldString(previous.get(0).getJsonString());
            account.setOldTime(previous.get(0).getUpdateTime());
            affected = accounts.updateAccount(account);
        }
        requireWrite(affected);
    }

    public List<AddressVideo> locationVideos(String place){return addressVideos.selectCrawledVideosAtAddress(TikTokLocationIdentity.key(place));}

    @Transactional(rollbackFor = Exception.class)
    public void saveLocationVideo(String serial,String place,Map<String,Object> captured) throws Exception {
        captured=TikTokIdentity.snapshot(captured);
        String key=TikTokLocationIdentity.key(place),uid=TikTokIdentity.videoKey(String.valueOf(captured.get("raw_id")));
        String suppliedAuthor=Objects.toString(captured.get("author"),"");
        String author=suppliedAuthor.isBlank()?"":TikTokIdentity.username(suppliedAuthor);
        AddressVideo old=addressVideos.selectAddressVideo(uid,key),row=new AddressVideo();
        if(old!=null)requireOwned(old.getDevId(),old.getJsonString(),serial);
        row.setUid(uid);row.setAddress(key);row.setDouyinId(author.isBlank()?null:TikTokIdentity.accountKey(author));row.setDevId(serial);
        row.setVideoIndex(old==null?((Number)captured.get("video_index")).longValue():old.getVideoIndex());
        row.setImagePath((String)captured.get("screenshot_path"));row.setVideoPath((String)captured.get("video_path"));row.setJsonPath((String)captured.get("json_path"));
        Map<String,Object> metadata=new LinkedHashMap<>();
        if(old!=null && old.getJsonString()!=null)metadata.putAll(JSON.parseObject(old.getJsonString()));
        captured.forEach((name,value)->{if(!name.equals("comments") && value!=null)metadata.put(name,value);});
        for(var alias:Map.of("likes_count","likes","comments_count","comments","share_count","shares","collect_count","collects").entrySet())
            if(captured.get(alias.getKey())!=null)metadata.put(alias.getValue(),captured.get(alias.getKey()));
        metadata.put("platform","tiktok");metadata.put("uid",uid);metadata.put("place_key",key);
        row.setJsonString(JSON.toJSONString(TikTokIdentity.snapshot(metadata)));
        if(captured.containsKey("comments")) {
            Map<String,Object> comments=new LinkedHashMap<>();
            if(old!=null && old.getContent()!=null && old.getContent().startsWith("["))for(Object item:JSON.parseArray(old.getContent()))comments.put(JSON.toJSONString(item),item);
            for(Object item:(List<?>)captured.get("comments")) {
                if(Boolean.TRUE.equals(captured.get("comment_profiles_enabled")) && item instanceof Map<?,?> fields
                        && !Boolean.TRUE.equals(captured.get("comment_collection_finished")) && Objects.toString(fields.get("user_uid"),"").isBlank())continue;
                comments.put(JSON.toJSONString(item),item);
            }
            row.setContent(JSON.toJSONString(comments.values()));
        }
        if(captured.get("publisher_info") instanceof Map<?,?> publisher) {
            row.setFollowCount(knownCount(publisher.get("follow_count")));row.setFansCount(knownCount(publisher.get("fans_count")));row.setLikesCount(knownCount(publisher.get("likes_count")));
        }
        if(old==null){row.setCreateTime(new Date());requireWrite(addressVideos.insertAddressVideo(row));}
        else requireWrite(addressVideos.updateCrawledAddressVideo(row));
        AddressVideo saved=addressVideos.selectAddressVideo(uid,key);
        if(saved==null)throw new IllegalStateException("TikTok 地点作品写入后无法读取: "+uid);
        archive.archive(saved);
    }

    private static Long knownCount(Object value){try{long number=Long.parseLong(String.valueOf(value));return number<0?null:number;}catch(NumberFormatException e){return null;}}

    public static boolean complete(AddressVideo row,String options) {
        if(options.contains("基本信息")) {
            JSONObject metadata=row.getJsonString()==null?new JSONObject():JSON.parseObject(row.getJsonString());
            JSONObject publisher=metadata.getJSONObject("publisher_info");
            if(publisher==null || !Objects.equals(publisher.getString("id"),row.getDouyinId()==null?null:row.getDouyinId().replaceFirst("^tiktok:","")))return false;
        }
        Video adapter=new Video();adapter.setUid(row.getUid());adapter.setVideoPath(row.getVideoPath());adapter.setJsonString(row.getJsonString());
        return complete(adapter,options);
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveVideo(String serial, String username, Map<String, Object> captured) throws Exception {
        captured=TikTokIdentity.snapshot(captured);
        String uid = TikTokIdentity.videoKey(String.valueOf(captured.get("raw_id")));
        Video old = videos.selectVideoByUId(uid);
        if(old!=null)requireOwned(old.getDevId(),old.getJsonString(),serial);
        Video video = new Video();
        video.setUid(uid); video.setDouyinId(TikTokIdentity.accountKey(username)); video.setDevId(serial);
        video.setVideoIndex(old != null ? old.getVideoIndex() : ((Number) captured.get("video_index")).longValue());
        video.setImagePath((String) captured.get("screenshot_path"));
        video.setVideoPath((String) captured.get("video_path"));
        video.setJsonPath((String) captured.get("json_path"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (old != null && old.getJsonString() != null) metadata.putAll(JSON.parseObject(old.getJsonString()));
        captured.forEach((key, value) -> {
            if (!"comments".equals(key) && value != null) metadata.put(key, value);
        });
        // 保持现有视频详情/统计页读取的字段名。
        for (Map.Entry<String, String> field : Map.of("likes_count", "likes", "comments_count", "comments",
                "share_count", "shares", "collect_count", "collects").entrySet()) {
            if (captured.get(field.getKey()) != null) metadata.put(field.getValue(), captured.get(field.getKey()));
        }
        metadata.put("platform", "tiktok"); metadata.put("uid", uid);
        video.setJsonString(JSON.toJSONString(TikTokIdentity.snapshot(metadata)));
        if (captured.containsKey("comments")) {
            Map<String, Object> unique = new LinkedHashMap<>();
            if (old != null && old.getContent() != null && old.getContent().startsWith("[")) {
                for (Object row : JSON.parseArray(old.getContent())) unique.put(JSON.toJSONString(row), row);
            }
            for (Object row : (List<?>) captured.get("comments")) {
                // Pending profiles stay in this run's memory until enrichment. Archiving one
                // now would create a second identity when its real user_uid is discovered.
                if (Boolean.TRUE.equals(captured.get("comment_profiles_enabled")) && row instanceof Map<?, ?> fields
                        && !Boolean.TRUE.equals(captured.get("comment_collection_finished"))
                        && Objects.toString(fields.get("user_uid"), "").isBlank()) continue;
                unique.put(JSON.toJSONString(row), row);
            }
            video.setContent(JSON.toJSONString(unique.values()));
        }
        if (old == null) {
            video.setCreateTime(new Date()); requireWrite(videos.insertVideo(video));
        } else {
            video.setId(old.getId()); requireWrite(videos.updateVideo(video));
        }
        // 与抖音共用已存在的事务转存逻辑；失败时保留/回滚源快照，不能把缺失评论记成完成。
        Video saved = videos.selectVideoByUId(uid);
        if (saved == null) throw new IllegalStateException("TikTok 视频写入后无法读取: " + uid);
        archive.archive(saved);
    }

    public static boolean complete(Video video, String options) {
        JSONObject metadata = video.getJsonString() == null ? new JSONObject() : JSON.parseObject(video.getJsonString());
        if (options.contains("视频") && !TikTokRecordingIntegrity.complete(video)) return false;
        if (options.contains("评论") && !metadata.getBooleanValue("comment_collection_finished") && !metadata.getBooleanValue("comments_complete")) return false;
        try {TikTokIdentity.videoKey(video.getUid());return true;}
        catch(IllegalArgumentException error){return false;}
    }

    private static void requireWrite(int affected) {
        if (affected != 1) throw new IllegalStateException("TikTok 数据写入失败，影响行数=" + affected);
    }

    private static void requireOwned(String device,String metadata,String serial) {
        if(Objects.equals(device,serial))return;
        try{if(metadata!=null && "tiktok".equals(JSON.parseObject(metadata).getString("platform")))return;}
        catch(RuntimeException ignored){ }
        throw new IllegalStateException("原始 ID 已存在其他来源的数据，保留原数据并停止该次写入");
    }
}
