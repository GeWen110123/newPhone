package com.phone.module.service.export;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.phone.adb.DeviceProfiles;
import com.phone.common.exception.CustomException;
import com.phone.module.domain.export.DataExportRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.UriUtils;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import java.util.zip.*;
import static com.phone.module.service.export.ExportSourceReader.*;

/** A single UTF-8 data.json plus original media; database rows are spooled, never page-limited. */
@Service
public class DataExportBundleService {
    private final ExportSourceReader reader;
    private final ObjectMapper json;
    private final TransactionTemplate snapshot;
    private final Path output;
    public DataExportBundleService(ExportSourceReader reader,ObjectMapper json,PlatformTransactionManager transactions,
                                  @Value("${phone.profile}") String output) {
        this.reader=reader;this.json=json;this.output=Path.of(output).toAbsolutePath().normalize();
        snapshot=new TransactionTemplate(transactions);snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }
    public void write(DataExportRequest request,Path work,Path destination,ExportProgress progress) throws IOException {
        Files.createDirectories(work);var bundle=new Bundle(request,work,progress);
        progress.phase("COLLECTING");
        try {
            try{snapshot.executeWithoutResult(status->bundle.collect());}finally{bundle.closeWriters();}
            bundle.pack(destination);
        }catch(UncheckedIOException error){throw error.getCause();}
    }
    private final class Bundle {
        final DataExportRequest request;final Path work;final ExportProgress progress;
        final Map<String,Path> sections=new LinkedHashMap<>();final Map<String,Long> counts=new LinkedHashMap<>();
        final Map<String,BufferedWriter> writers=new LinkedHashMap<>();
        final Set<String> roots=new LinkedHashSet<>(),people=new LinkedHashSet<>(),relationPeople=new LinkedHashSet<>();
        final Map<String,Set<String>> platforms=new HashMap<>();
        final Map<String,Media> media=new LinkedHashMap<>();final Map<Path,Media> originals=new LinkedHashMap<>();
        final Map<String,Edge> edges=new LinkedHashMap<>();
        final Map<String,Set<String>> seen=new HashMap<>();
        final Filter videos,addressVideos,scopeComments,scopeInteractions,scopeAddressInteractions;
        boolean found;long unavailable,external;
        Bundle(DataExportRequest request,Path work,ExportProgress progress) {
            this.request=request;this.work=work;this.progress=progress;
            boolean address=request.type.equals("ADDRESS"),mixed=request.type.equals("MIXED");
            var targetAliases=aliases(mixed?request.personTargets:request.targets);
            Filter selected=mixed?ids("v.douyin_id",targetAliases).or(ids("v.address",aliases(request.addressTargets))):ids(address?"v.address":"v.douyin_id",targetAliases);
            videos=request.all?Filter.of(address?"v.address is not null and trim(v.address)<>''":"1=1"):selected;
            addressVideos=videos;
            Filter comments=videoExists("c.uid",videos,addressVideos);
            if(!address)comments=request.all?Filter.of("1=1"):comments.or(ids("c.user_uid",targetAliases)).or(ids("c.user_douyin",targetAliases));
            scopeComments=comments;
            var personInteractions=ids("r.douyin_id",targetAliases).or(ids("r.account_name",targetAliases));
            scopeInteractions=address?videoExists("r.v_uid",videos,addressVideos):mixed?videoExists("r.v_uid",videos,addressVideos).or(personInteractions):request.all?Filter.of("1=1"):personInteractions;
            scopeAddressInteractions=address?videoExists("r.a_v_id",videos,addressVideos):mixed?videoExists("r.a_v_id",videos,addressVideos).or(personInteractions):request.all?Filter.of("1=1"):personInteractions;
            if(!address && !request.all)(mixed?request.personTargets:request.targets).forEach(value->person(roots,value));
        }
        void collect() {
            read("video","v",videos,row->{
                person(roots,row.get("douyin_id"));rememberPlatform(row);
                if(request.has("VIDEOS")){save("video",row);videoMedia(row);}
            });
            read("address_video","v",addressVideos,row->{
                person(roots,row.get("douyin_id"));rememberPlatform(row);
                if(request.has("VIDEOS")){save("address_video",row);videoMedia(row);}
            });
            read("comment","c",scopeComments,row->{
                if(!request.type.equals("PERSON") || request.all)person(roots,row.get("user_uid"));
                if(request.has("VIDEOS")){save("comment",row);profileMedia(row);}
            });
            read("account_content","r",scopeInteractions,row->{
                if(!request.type.equals("PERSON") || request.all)person(roots,row.get("douyin_id"));
                if(request.has("VIDEOS")){save("account_content",row);profileMedia(row);}
            });
            read("address_account_content","r",scopeAddressInteractions,row->{
                if(!request.type.equals("PERSON") || request.all)person(roots,row.get("douyin_id"));
                if(request.has("VIDEOS")){save("address_account_content",row);profileMedia(row);}
            });
            if(!request.type.equals("PERSON")) {
                Filter filter=request.all?Filter.of("1=1"):ids("a.douyin_id",aliases(request.type.equals("MIXED")?request.addressTargets:request.targets));
                reader.read("account","a",filter,row->{
                    progress.checkCancelled();
                    if(!request.all || isAddressProfile(row)){
                        found=true;if(request.has("PERSONAL_INFO")){save("address_profiles",row);profileMedia(row);}
                    }
                });
            }else if(request.all) {
                reader.read("account","a",Filter.of("1=1"),row->{if(!isAddressProfile(row)){person(roots,row.get("douyin_id"));found=true;}});
                // People with only a portrait or a relation list are still legitimate export targets.
                reader.read("ai_persona_profile","a",Filter.of("1=1"),row->{person(roots,row.get("douyin_id"));found=true;});
                for(String table:List.of("account_follow_user","account_fans_user"))reader.read(table,"r",Filter.of("1=1"),row->{person(roots,row.get("douyin_id"));person(roots,row.get("v_uid"));found=true;});
            }
            people.addAll(roots);
            if(request.has("SOCIAL_RELATIONS")) {
                for(String table:List.of("account_follow_user","account_fans_user")) {
                    readPeople(table,roots,ids->ids("r.douyin_id",ids).or(ids("r.v_uid",ids)),row->{
                        save(table,row);profileMedia(row);person(relationPeople,row.get("douyin_id"));person(relationPeople,row.get("v_uid"));
                        String owner=canonical(row.get("douyin_id")),other=canonical(row.get("v_uid"));
                        if(!owner.isBlank() && !other.isBlank() && !owner.equals(other)) {
                            String from=table.equals("account_follow_user")?owner:other,to=table.equals("account_follow_user")?other:owner;
                            String platform=platform(row),key=platform+"\u0000"+from+"\u0000"+to;
                            var edge=edges.computeIfAbsent(key,ignored->new Edge(platform,from,to));edge.observedIn.add(table);
                        }
                    });
                }
                people.addAll(relationPeople);
            }
            Set<String> profilePeople=new LinkedHashSet<>();
            if(request.has("PERSONAL_INFO"))profilePeople.addAll(people);
            if(request.has("SOCIAL_RELATIONS"))profilePeople.addAll(relationPeople);
            readPeople("account",profilePeople,ids->ids("r.douyin_id",ids),row->{save("account",row);rememberPlatform(row);profileMedia(row);});
            if(request.has("PERSONAL_INFO"))readPeople("account_ip",people,ids->ids("r.douyin_id",ids),row->save("account_ip",row));
            if(request.has("AI_PERSONA"))readPeople("ai_persona_profile",people,ids->ids("r.douyin_id",ids),row->save("ai_persona_profile",row));
            // Test target existence even when its only data belongs to an unselected content category.
            if(!found && !request.type.equals("ADDRESS"))for(String table:List.of("account","ai_persona_profile","account_follow_user","account_fans_user"))
                readPeople(table,roots,ids->ids("r.douyin_id",ids),row->{});
            if(!found)throw new CustomException("没有找到所选范围的已采集数据",404);
        }
        void read(String table,String alias,Filter filter,Consumer<Map<String,Object>> sink) {
            reader.read(table,alias,filter,row->{progress.checkCancelled();found=true;sink.accept(row);});
        }
        void readPeople(String table,Set<String> ids,Function<Collection<String>,Filter> filter,Consumer<Map<String,Object>> sink) {
            var values=new ArrayList<>(ids);
            for(int start=0;start<values.size();start+=256) {
                var chunk=aliases(values.subList(start,Math.min(values.size(),start+256)));
                read(table,"r",filter.apply(chunk),row->{
                    String key=Objects.toString(row.get("id"),"");
                    if(key.isBlank() || seen.computeIfAbsent(table,ignored->new HashSet<>()).add(key))sink.accept(row);
                });
            }
        }
        void save(String section,Map<String,Object> original) {
            progress.checkCancelled();var row=new LinkedHashMap<>(original);row.putIfAbsent("platform",platform(row));
            Path file=sections.computeIfAbsent(section,name->work.resolve(name+".jsonl"));
            try{
                BufferedWriter writer=writers.get(section);
                if(writer==null){writer=Files.newBufferedWriter(file,StandardCharsets.UTF_8);writers.put(section,writer);}
                writer.write(json.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsString(row));writer.newLine();
            }catch(IOException error){throw new UncheckedIOException(error);}
            long count=counts.merge(section,1L,Long::sum);progress.record(section,count);
        }
        void closeWriters() throws IOException {
            IOException failure=null;for(var writer:writers.values())try{writer.close();}catch(IOException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
            if(failure!=null)throw failure;
        }
        void rememberPlatform(Map<String,Object> row) {
            String id=canonical(row.get("douyin_id"));if(!id.isBlank())platforms.computeIfAbsent(id,ignored->new LinkedHashSet<>()).add(platform(row));
        }
        String platform(Map<String,Object> row) {
            String named=rootValue(row.get("json_string"),"platform").toLowerCase(Locale.ROOT);
            if(Set.of("douyin","tiktok").contains(named))return named;
            if(Objects.toString(row.get("douyin_id"),"").startsWith("tiktok:"))return "tiktok";
            String device=Objects.toString(row.get("dev_id"),"");
            if(!device.isBlank())return DeviceProfiles.isTikTok(device)?"tiktok":"douyin";
            var known=platforms.get(canonical(row.get("douyin_id")));return known!=null && known.size()==1?known.iterator().next():"unknown";
        }
        boolean isAddressProfile(Map<String,Object> row) {
            return rootValue(row.get("json_string"),"target_type").equals("location") || !rootValue(row.get("json_string"),"address").isBlank();
        }
        void videoMedia(Map<String,Object> row) {
            addMedia(Objects.toString(row.get("video_path"),""),"VIDEO");
            addMedia(Objects.toString(row.get("json_path"),""),"RAW_JSON");profileMedia(row);
        }
        void profileMedia(Object value) {
            JsonNode node=value instanceof JsonNode tree?tree:json.valueToTree(value);
            if(node.isObject())node.fields().forEachRemaining(field->{
                if(field.getValue().isTextual()) {
                    String text=field.getValue().asText(),name=field.getKey();
                    if(Set.of("json_string","old_string","profile_text","content").contains(name))embeddedMedia(text);
                    else if(name.equals("capture_snapshot_path"))addMedia(text,"RAW_JSON");
                    else if(request.includeImages && Set.of("avatar","avatar_path","touxiang","zhuye","screenshot_path","profile_image","image_path","comment_image_path","address_image").contains(name))addMedia(text,"IMAGE");
                }else if(field.getValue().isContainerNode())profileMedia(field.getValue());
            });
            else if(node.isArray())node.forEach(this::profileMedia);
        }
        String rootValue(Object value,String name) {
            if(value==null)return "";
            try(var parser=json.getFactory().createParser(value.toString())) {
                if(parser.nextToken()!=JsonToken.START_OBJECT)return "";
                while(parser.nextToken()==JsonToken.FIELD_NAME){String field=parser.currentName();parser.nextToken();if(name.equals(field) && parser.currentToken().isScalarValue())return parser.getValueAsString("");parser.skipChildren();}
            }catch(IOException ignored){ }return "";
        }
        void embeddedMedia(String text) {
            if(text.isBlank())return;
            try(var parser=json.getFactory().createParser(text)) {
                while(parser.nextToken()!=null) {
                    progress.checkCancelled();
                    if(parser.currentToken()!=JsonToken.FIELD_NAME)continue;
                    String name=parser.currentName();JsonToken token=parser.nextToken();
                    if(token!=JsonToken.VALUE_STRING)continue;
                    String value=parser.getText();
                    if(Set.of("json_string","old_string","profile_text","content").contains(name) && (value.startsWith("{") || value.startsWith("[")))embeddedMedia(value);
                    else if(name.equals("capture_snapshot_path"))addMedia(value,"RAW_JSON");
                    else if(request.includeImages && Set.of("avatar","avatar_path","touxiang","zhuye","screenshot_path","profile_image","image_path","comment_image_path","address_image").contains(name))addMedia(value,"IMAGE");
                }
            }catch(IOException ignored){ /* The untouched source text remains in the exported record. */ }
        }
        void addMedia(String source,String kind) {
            if(source.isBlank() && !kind.equals("VIDEO"))return;
            String key=source.isBlank()?"missing-video-"+media.size():source;
            if(media.containsKey(key))return;
            var item=new Media(source,kind);media.put(key,item);
            if(source.isBlank()){item.status="NO_PATH";return;}
            if(source.matches("(?i)^https?://.*")){item.status="EXTERNAL_URL";return;}
            try {
                String path=source.replace('\\','/');
                if(path.startsWith("/profile/"))path=UriUtils.decode(path.substring(9),StandardCharsets.UTF_8);
                Path candidate=output.resolve(path).normalize();
                if(!candidate.startsWith(output)){item.status="OUTSIDE_OUTPUT_DIRECTORY";return;}
                if(!Files.isRegularFile(candidate)){item.status="MISSING";return;}
                Path real=candidate.toRealPath();if(!real.startsWith(output.toRealPath())){item.status="OUTSIDE_OUTPUT_DIRECTORY";return;}
                String name=real.getFileName().toString().toLowerCase(Locale.ROOT);
                if(kind.equals("VIDEO") && !name.matches(".*\\.(mp4|m4v|mov|webm|avi|mkv|ts|3gp|flv)$")
                        || kind.equals("IMAGE") && !name.matches(".*\\.(png|jpe?g|webp|gif|bmp|heic|avif|svg)$")){item.status="UNSUPPORTED_MEDIA_TYPE";return;}
                item.local=real;item.size=Files.size(real);
                Media original=originals.get(real);
                if(original!=null){item.original=original;item.status="ALIAS";return;}
                originals.put(real,item);
                if(!kind.equals("RAW_JSON"))item.entry=(kind.equals("VIDEO")?"videos/":"images/")+String.format(Locale.ROOT,"%06d_",originals.size())+safeName(real.getFileName().toString());
                item.status="PENDING";
            }catch(IllegalArgumentException error){item.status="INVALID_PATH";}
            catch(IOException error){item.status="UNREADABLE";}
        }
        void pack(Path destination) throws IOException {
            progress.phase("PACKING");long total=originals.values().stream().filter(item->!item.kind.equals("RAW_JSON")).mapToLong(item->item.size).sum();
            long files=originals.values().stream().filter(item->!item.kind.equals("RAW_JSON")).count(),processed=0,finished=0;
            progress.media(0,total,0,files);
            try(var zip=new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(destination)),StandardCharsets.UTF_8)) {
                byte[] buffer=new byte[65536];
                for(Media item:originals.values()) {
                    progress.checkCancelled();if(item.kind.equals("RAW_JSON"))continue;
                    InputStream input;
                    try{input=Files.newInputStream(item.local);}catch(IOException error){item.status="MISSING";total-=item.size;files--;progress.media(processed,total,finished,files);continue;}
                    try(input) {
                        zip.setLevel(1);zip.putNextEntry(new ZipEntry(item.entry));
                        MessageDigest digest;try{digest=MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException error){throw new IllegalStateException(error);}
                        long copied=0;int length;
                        while((length=input.read(buffer))!=-1){progress.checkCancelled();zip.write(buffer,0,length);digest.update(buffer,0,length);copied+=length;processed+=length;progress.media(processed,total,finished,files);}
                        if(copied!=item.size)throw new IOException("原始文件在导出过程中发生变化，请重试");
                        zip.closeEntry();item.status="EXPORTED";item.sha256=HexFormat.of().formatHex(digest.digest());finished++;progress.media(processed,total,finished,files);
                    }
                }
                progress.phase("WRITING_JSON");zip.setLevel(6);zip.putNextEntry(new ZipEntry("data.json"));
                try(JsonGenerator generator=json.getFactory().createGenerator(zip).disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET)){
                    generator.writeStartObject();generator.writeNumberField("formatVersion",2);generator.writeStringField("exportedAt",Instant.now().toString());
                    generator.writeObjectField("request",request);generator.writeStringField("platformScope","ALL");
                    generator.writeStringField("videoScope",request.type.equals("MIXED")?"SELECTED_PERSONS_AND_ADDRESSES":request.type.equals("ADDRESS")?"SELECTED_ADDRESSES_ONLY":"SELECTED_PERSONS");
                    generator.writeStringField("relationExpansion","ONE_HOP_EXISTING_DATA");generator.writeBooleanField("collectionTriggered",false);
                    generator.writeObjectField("rootPersonIds",roots);generator.writeObjectField("relatedPersonIds",relationPeople);
                    generator.writeObjectFieldStart("records");
                    for(String section:List.of("address_profiles","account","account_ip","video","address_video","comment","account_content","address_account_content","ai_persona_profile","account_follow_user","account_fans_user")) {
                        generator.writeArrayFieldStart(section);Path file=sections.get(section);
                        if(file!=null)try(var lines=Files.newBufferedReader(file,StandardCharsets.UTF_8)){
                            String line;while((line=lines.readLine())!=null){progress.checkCancelled();try(var parser=json.getFactory().createParser(line)){parser.nextToken();generator.copyCurrentStructure(parser);}}
                        }
                        generator.writeEndArray();
                    }
                    generator.writeEndObject();generator.writeArrayFieldStart("socialEdges");
                    for(Edge edge:edges.values()){
                        var entry=new LinkedHashMap<String,Object>();entry.put("platform",edge.platform);entry.put("from",edge.from);entry.put("to",edge.to);entry.put("observedIn",edge.observedIn);
                        entry.put("mutual",edges.containsKey(edge.platform+"\u0000"+edge.to+"\u0000"+edge.from));generator.writeObject(entry);
                    }
                    generator.writeEndArray();generator.writeArrayFieldStart("rawJsonArchives");
                    for(Media item:originals.values())if(item.kind.equals("RAW_JSON")) {
                        progress.checkCancelled();generator.writeStartObject();generator.writeStringField("source",item.source);
                        Reader input;try{input=Files.newBufferedReader(item.local,StandardCharsets.UTF_8);}catch(IOException error){item.status="MISSING";generator.writeStringField("status",item.status);generator.writeEndObject();continue;}
                        try(input){generator.writeStringField("status","INCLUDED");generator.writeFieldName("raw");generator.writeString(input,-1);item.status="INCLUDED";}
                        generator.writeEndObject();
                    }
                    generator.writeEndArray();generator.writeArrayFieldStart("files");
                    for(Media item:media.values()) {
                        Media actual=item.original==null?item:item.original;
                        var entry=new LinkedHashMap<String,Object>();entry.put("source",item.source);entry.put("kind",item.kind);entry.put("status",actual.status);
                        if(actual.entry!=null && actual.status.equals("EXPORTED")){entry.put("entry",actual.entry);entry.put("size",actual.size);entry.put("sha256",actual.sha256);}
                        if(actual.status.equals("EXTERNAL_URL"))external++;
                        else if(!Set.of("EXPORTED","INCLUDED").contains(actual.status))unavailable++;
                        generator.writeObject(entry);
                    }
                    generator.writeEndArray();generator.writeObjectField("recordCounts",counts);
                    generator.writeNumberField("unavailableFileCount",unavailable);generator.writeNumberField("externalResourceCount",external);
                    generator.writeEndObject();
                }
                zip.closeEntry();progress.phase("FINALIZING");
            }
            progress.completed(new LinkedHashMap<>(counts),unavailable,external);
        }
    }
    private Filter videoExists(String uid,Filter videos,Filter addressVideos) {
        String equal=reader.sameIdentifier("v.uid",uid);
        return new Filter("exists (select 1 from video v where "+equal+" and ("+videos.sql()+")) or exists (select 1 from address_video v where "+equal+" and ("+addressVideos.sql()+"))",concat(videos.args(),addressVideos.args()));
    }
    private static List<Object> concat(List<Object> first,List<Object> second){var result=new ArrayList<>(first);result.addAll(second);return result;}
    private static String canonical(Object value) {
        String text=Objects.toString(value,"").trim();
        if(text.startsWith("tiktok:place:"))return text.substring(13);
        return text.startsWith("tiktok:")?text.substring(7):text;
    }
    private static void person(Set<String> ids,Object value){String id=canonical(value);if(!id.isBlank())ids.add(id);}
    private static Set<String> aliases(Collection<String> ids) {
        Set<String> result=new LinkedHashSet<>();for(String original:ids){String id=canonical(original);result.add(id);result.add("tiktok:"+id);result.add("tiktok:place:"+id);}return result;
    }
    public static String safeName(String name) {
        String safe=name.replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]","_").replaceAll("\\.{2,}","_").replaceAll("^\\.+|\\.+$","_").trim();
        return safe.isBlank()?"data":safe.substring(0,safe.offsetByCodePoints(0,Math.min(100,safe.codePointCount(0,safe.length()))));
    }
    private static final class Media {
        final String source,kind;String status,entry,sha256;Path local;long size;Media original;
        Media(String source,String kind){this.source=source;this.kind=kind;}
    }
    private static final class Edge {
        final String platform,from,to;final Set<String> observedIn=new LinkedHashSet<>();
        Edge(String platform,String from,String to){this.platform=platform;this.from=from;this.to=to;}
    }
}
