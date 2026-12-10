import com.alibaba.fastjson.*;
import com.phone.adb.*;
import com.phone.common.config.RuoYiConfig;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.*;

/** Stage copies while a worker runs; apply only when this TikTok device is idle. Never deletes files. */
public final class TikTokFileMigration {
    static final String DEVICE="192.168.0.27:5555", USER="tiktok:yua_mikami";
    static Path root, tiktok, report;
    static final Map<String,String> replacements=new LinkedHashMap<>();
    static final Map<String,Integer> indices=new HashMap<>();
    static final List<Map<String,Object>> files=new ArrayList<>();
    static final Map<Object,String> exportedResults=new LinkedHashMap<>();
    record Table(String name,List<String> columns,List<Map<String,Object>> rows) { }
    record Change(Object value,boolean changed) { }
    public static void main(String[] args) throws Exception {
        if(args.length!=4 || !Set.of("--stage","--apply").contains(args[2])) throw new IllegalArgumentException("repo snapshot --stage|--apply reportDirectory");
        boolean apply=args[2].equals("--apply");
        TikTokSnapshotImport.main(new String[]{args[0],args[1],DEVICE,"--check"});
        root=TikTokSnapshotImport.root.toAbsolutePath().normalize();tiktok=root.resolve("tiktok");
        report=Path.of(args[3]).toAbsolutePath().normalize();Files.createDirectories(report);
        new RuoYiConfig().setProfile(root.toString());TikTokPaths.initialize(tiktok);
        if(apply && TikTokSnapshotImport.jdbc.queryForObject("select count(*) from video_tags where dev_id=? and status='1'",Integer.class,DEVICE)>0)
            throw new IllegalStateException("Device is still collecting; only --stage is allowed");
        List<Table> tables=load();
        for(Table table:tables) if(table.name.equals("video")) for(var row:table.rows)
            indices.put(row.get("uid").toString().substring(7),((Number)row.get("video_index")).intValue());
        Set<String> references=new LinkedHashSet<>();
        for(Table table:tables) for(var row:table.rows) for(String column:table.columns) collect(row.get(column),references);
        Set<Path> staged=new HashSet<>();
        for(String reference:references) {
            Path source=path(reference);
            if(source==null || canonical(source)) continue;
            if(!Files.isRegularFile(source) || !source.toRealPath().startsWith(tiktok.toRealPath())) throw new IllegalStateException("Missing/outside source: "+source);
            Path target=target(source).toAbsolutePath().normalize();
            if(!target.startsWith(tiktok)) throw new IllegalStateException("Destination escaped TikTok output");
            Files.createDirectories(target.getParent());
            if(!target.getParent().toRealPath().startsWith(tiktok.toRealPath())) throw new IllegalStateException("Destination parent escaped TikTok output");
            String hash=hash(source);
            if(Files.exists(target) && !hash.equals(hash(target))) throw new IllegalStateException("Destination collision: "+target);
            if(!Files.exists(target)) Files.copy(source,target,StandardCopyOption.COPY_ATTRIBUTES);
            if(!hash.equals(hash(target))) throw new IllegalStateException("Copy verification failed: "+target);
            replacements.put(DouyinPathUtils.webPath(source.toString()),DouyinPathUtils.webPath(target.toString()));
            replacements.put(source.toString(),target.toString());
            replacements.put(source.toString().replace('\\','/'),target.toString().replace('\\','/'));
            if(staged.add(source)) files.add(new LinkedHashMap<>(Map.of("source",source.toString(),"target",target.toString(),"sourceSha256",hash,"targetSha256",hash)));
            Path log=Path.of(source+".adb.log");
            if(source.toString().endsWith(".mp4") && Files.isRegularFile(log) && staged.add(log)) {
                Path targetLog=Path.of(target+".adb.log");String logHash=hash(log);
                if(Files.exists(targetLog) && !logHash.equals(hash(targetLog))) throw new IllegalStateException("Log destination collision");
                if(!Files.exists(targetLog)) Files.copy(log,targetLog,StandardCopyOption.COPY_ATTRIBUTES);
                if(!logHash.equals(hash(targetLog))) throw new IllegalStateException("Log copy verification failed");
                files.add(new LinkedHashMap<>(Map.of("source",log.toString(),"target",targetLog.toString(),"sourceSha256",logHash,"targetSha256",hash(targetLog))));
            }
        }
        exportFinishedResults(tables);
        write("path-map.json",files);write("before-database.json",tables.stream().collect(java.util.stream.Collectors.toMap(Table::name,Table::rows)));
        int[] changed={0};
        if(apply) {
            // Final result JSON contains the same image paths as the database.
            for(var entry:files) {
                Path target=Path.of(entry.get("target").toString());
                if(!target.toString().endsWith(".json")) continue;
                Change rewritten=rewrite(Files.readString(target));
                if(rewritten.changed) {
                    Path backup=report.resolve("original-json").resolve(target.getFileName());Files.createDirectories(backup.getParent());Files.copy(target,backup);
                    Files.writeString(target,rewritten.value.toString());entry.put("targetSha256",hash(target));
                }
            }
            var tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(TikTokSnapshotImport.jdbc.getDataSource())));
            tx.executeWithoutResult(status->{
                for(Table table:tables) for(var row:table.rows) {
                    List<String> sets=new ArrayList<>(),guards=new ArrayList<>();List<Object> values=new ArrayList<>(),old=new ArrayList<>();
                    for(String column:table.columns) {
                        Change value=rewrite(row.get(column));
                        String resultPath=table.name.equals("video")?exportedResults.get(row.get("id")):null;
                        if(resultPath!=null && column.equals("json_path")) value=new Change(resultPath,!Objects.equals(resultPath,row.get(column)));
                        if(resultPath!=null && column.equals("json_string")) {
                            JSONObject metadata=JSON.parseObject(Objects.toString(value.value,"{}"));metadata.put("json_path",resultPath);
                            value=new Change(metadata.toJSONString(),true);
                        }
                        if(!value.changed) continue;
                        sets.add(column+"=?");values.add(value.value);
                        guards.add(column+" <=> ?");old.add(row.get(column));
                    }
                    if(sets.isEmpty()) continue;
                    values.add(row.get("id"));values.addAll(old);
                    int count=TikTokSnapshotImport.jdbc.update("update "+table.name+" set "+String.join(",",sets)+" where id=? and "+String.join(" and ",guards),values.toArray());
                    if(count!=1) throw new IllegalStateException("Concurrent update; migration rolled back: "+table.name+" id="+row.get("id"));
                    changed[0]++;
                }
            });
        }
        write("path-map.json",files);
        Map<String,Object> result=new LinkedHashMap<>();result.put("mode",apply?"applied":"staged_copies_only");result.put("root",tiktok.toString());
        result.put("files",files.size());result.put("rowsUpdated",changed[0]);result.put("areas",TikTokPaths.AREAS);
        result.put("finalCommentResults",exportedResults.size());
        if(apply) {
            Set<String> remaining=new LinkedHashSet<>();
            for(Table table:load()) for(var row:table.rows) for(String column:table.columns) collect(row.get(column),remaining);
            long unresolved=remaining.stream().map(TikTokFileMigration::path).filter(Objects::nonNull).filter(p->!canonical(p)).count();
            long missing=remaining.stream().map(TikTokFileMigration::path).filter(Objects::nonNull).filter(p->!Files.isRegularFile(p)).count();
            result.put("unresolvedReferences",unresolved);
            result.put("missingReferences",missing);
            if(unresolved!=0 || missing!=0) throw new IllegalStateException("Unresolved/missing assets; do not clean aliases");
            write("after-database.json",load().stream().collect(java.util.stream.Collectors.toMap(Table::name,Table::rows)));
        }
        write("report.json",result);System.out.println(JSON.toJSONString(result,true));System.out.println("MIGRATION_REPORT="+report);
    }
    static void exportFinishedResults(List<Table> tables) throws Exception {
        for(Table table:tables) if(table.name.equals("video")) for(var row:table.rows) {
            JSONObject metadata=JSON.parseObject(Objects.toString(row.get("json_string"),"{}"));
            if(!metadata.getBooleanValue("comment_collection_finished") || !Objects.toString(row.get("json_path"),"").isBlank()) continue;
            String uid=row.get("uid").toString(),raw=uid.substring(7);
            Path file=TikTokPaths.comments(tiktok,DEVICE,raw);
            List<Map<String,Object>> comments=new ArrayList<>();
            for(var stored:TikTokSnapshotImport.jdbc.queryForList("select * from comment where uid=? order by id",uid)) {
                var comment=new LinkedHashMap<String,Object>(stored);comment.put("id",comments.size());
                comment.put("text",comment.remove("comment_text"));comment.put("replyTo",comment.remove("reply_to"));comment.put("time",comment.remove("comment_time"));
                comment.remove("create_time");comment.remove("status");comment.remove("uid");comment.remove("user_douyin");
                @SuppressWarnings("unchecked") Map<String,Object> normalized=(Map<String,Object>)rewrite(comment).value;comments.add(normalized);
            }
            Map<String,Object> result=new LinkedHashMap<>();result.put("comments",comments);result.put("totalComments",metadata.getLongValue("comments_count"));
            result.put("complete",metadata.getBooleanValue("comments_complete"));result.put("collection_finished",true);
            result.put("end_reason",metadata.getString("comments_end_reason"));result.put("json_path",file.toString());
            Files.writeString(file,JSON.toJSONString(result));exportedResults.put(row.get("id"),DouyinPathUtils.webPath(file.toString()));
        }
        write("exported-results.json",exportedResults);
    }
    static List<Table> load() {
        var jdbc=TikTokSnapshotImport.jdbc;
        return List.of(new Table("account",List.of("json_string","old_string"),jdbc.queryForList("select id,json_string,old_string from account where douyin_id=? and dev_id=?",USER,DEVICE)),
                new Table("video",List.of("video_path","image_path","json_path","json_string","content"),jdbc.queryForList("select id,uid,video_index,video_path,image_path,json_path,json_string,content from video where douyin_id=? and dev_id=?",USER,DEVICE)),
                new Table("comment",List.of("touxiang","zhuye","profile_text"),jdbc.queryForList("select c.id,c.touxiang,c.zhuye,c.profile_text from comment c join video v on cast(c.uid as binary)=cast(v.uid as binary) where c.user_douyin=? and v.douyin_id=? and v.dev_id=?",USER,USER,DEVICE)),
                new Table("run_log",List.of("runing_detail"),jdbc.queryForList("select id,runing_detail from run_log where dev_id=? and (douyinId=? or userId=?)",DEVICE,USER,USER)));
    }
    static void collect(Object value,Set<String> refs) {
        if(value instanceof Map<?,?> map) {map.values().forEach(v->collect(v,refs));return;}
        if(value instanceof List<?> list) {list.forEach(v->collect(v,refs));return;}
        if(!(value instanceof String s)) return;
        if(path(s)!=null) {refs.add(s);return;}
        if((s.startsWith("{")||s.startsWith("[")) && (s.contains("/profile/tiktok/")||s.contains("tiktok\\\\")))
            try {collect(JSON.parse(s),refs);} catch(JSONException ignored) { }
    }
    static Path path(String value) {
        try {
            Path file=value.startsWith("/profile/tiktok/")?root.resolve(value.substring(9)).normalize():
                    value.startsWith(tiktok.toString())||value.startsWith(tiktok.toString().replace('\\','/'))?Path.of(value).toAbsolutePath().normalize():null;
            return file!=null && file.startsWith(tiktok) && !file.equals(tiktok)?file:null;
        } catch(Exception ignored) {return null;}
    }
    static boolean canonical(Path file) {return TikTokPaths.AREAS.contains(tiktok.relativize(file).getName(0).toString());}
    static Path target(Path source) throws Exception {
        String name=source.getFileName().toString();
        Matcher uuid=Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}").matcher(name);
        if(name.endsWith(".png") && uuid.find()) {
            if(name.startsWith("avatar_")) return TikTokPaths.profile(tiktok,"touxiang",uuid.group());
            if(name.startsWith("profile_")||name.startsWith("commenter_")) return TikTokPaths.profile(tiktok,"zhuye",uuid.group());
            String raw=name.substring(0,name.indexOf('_'));
            Integer index=indices.get(raw);if(index!=null) return TikTokPaths.screenshot(tiktok,index,Files.getLastModifiedTime(source).toMillis());
        }
        Matcher movie=Pattern.compile("^(\\d+)_(\\d+)(?:_part(\\d+))?\\.mp4$").matcher(name);
        if(movie.matches()) {
            Integer index=indices.get(movie.group(1));if(index==null) throw new IllegalStateException("Unknown video index: "+source);
            String filename=String.format("video_%03d_%s",index,movie.group(2))+(movie.group(3)==null?".mp4":String.format("_part%02d.mp4",Integer.parseInt(movie.group(3))+1));
            return TikTokPaths.videoDirectory(tiktok,"yua_mikami").resolve(filename);
        }
        Matcher comments=Pattern.compile("^(\\d+)_comments\\.json$").matcher(name);
        if(comments.matches()) return TikTokPaths.comments(tiktok,DEVICE,comments.group(1));
        throw new IllegalStateException("Unrecognized referenced asset: "+source);
    }
    static Change rewrite(Object value) {
        if(value instanceof Map<?,?> map) {
            boolean changed=false;Map<String,Object> result=new LinkedHashMap<>();
            for(var entry:map.entrySet()){Change child=rewrite(entry.getValue());result.put(entry.getKey().toString(),child.value);changed|=child.changed;}
            return new Change(changed?result:value,changed);
        }
        if(value instanceof List<?> list) {
            boolean changed=false;List<Object> result=new ArrayList<>();
            for(Object item:list){Change child=rewrite(item);result.add(child.value);changed|=child.changed;}
            return new Change(changed?result:value,changed);
        }
        if(!(value instanceof String text)) return new Change(value,false);
        String exact=replacements.get(text);if(exact!=null) return new Change(exact,!exact.equals(text));
        if((text.startsWith("{")||text.startsWith("[")) && (text.contains("/profile/tiktok/")||text.contains("tiktok\\\\"))) {
            try {Change nested=rewrite(JSON.parse(text));if(nested.changed)return new Change(JSON.toJSONString(nested.value),true);}
            catch(JSONException ignored) { }
        }
        String result=text;
        for(String area:List.of("runs","failures","trace")) {
            result=result.replace(tiktok.resolve(area).toString()+"\\",tiktok.resolve("videosDir").resolve(area).toString()+"\\");
            result=result.replace(tiktok.resolve(area).toString().replace('\\','/')+"/",tiktok.resolve("videosDir").resolve(area).toString().replace('\\','/')+"/");
        }
        return new Change(result,!result.equals(text));
    }
    static String hash(Path file) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(var stream=Files.newInputStream(file)){byte[] bytes=new byte[65536];int count;while((count=stream.read(bytes))>=0)digest.update(bytes,0,count);}
        return HexFormat.of().formatHex(digest.digest());
    }
    static void write(String name,Object value) throws Exception {Files.writeString(report.resolve(name),JSON.toJSONString(value,true));}
}
