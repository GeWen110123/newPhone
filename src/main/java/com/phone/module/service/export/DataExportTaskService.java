package com.phone.module.service.export;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.phone.common.exception.CustomException;
import com.phone.module.domain.export.DataExportRequest;
import org.springframework.beans.factory.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.*;

/** Durable, owner-scoped export jobs. Archives live outside the public /profile resource tree. */
@Service
public class DataExportTaskService {
    private static final Logger LOG=Logger.getLogger(DataExportTaskService.class.getName());
    private static final Set<String> ACTIVE=Set.of("QUEUED","RUNNING","CANCELLING"),READY=Set.of("READY","READY_WITH_WARNINGS");
    private final Path root;private final ObjectMapper json;private final DataExportBundleService bundles;
    private final ThreadPoolTaskExecutor executor;
    private final Map<String,StoredTask> jobs=new ConcurrentHashMap<>();private final Map<String,Ticket> tickets=new ConcurrentHashMap<>();
    public DataExportTaskService(DataExportBundleService bundles,ObjectMapper json,
            @Qualifier("dataExportExecutor") ThreadPoolTaskExecutor executor,
            @Value("${phone.profile}") String profile,@Value("${phone.export-directory:}") String directory) throws IOException {
        this.bundles=bundles;this.json=json;this.executor=executor;
        Path publicRoot=Path.of(profile).toAbsolutePath().normalize();
        root=(directory.isBlank()?publicRoot.resolveSibling(publicRoot.getFileName()+"_exports"):Path.of(directory)).toAbsolutePath().normalize();
        Files.createDirectories(root);
        if(root.startsWith(publicRoot) || Files.exists(publicRoot) && root.toRealPath().startsWith(publicRoot.toRealPath()))
            throw new IllegalArgumentException("导出目录必须位于公开采集资源目录之外");
        recover();
    }
    public Map<String,Object> create(DataExportRequest input,String owner) throws IOException {
        if(input==null)throw new CustomException("请选择需要导出的内容",400);
        var job=new StoredTask();job.id=UUID.randomUUID().toString();job.owner=owner;job.request=input.normalized();
        job.createdAt=Instant.now().toString();job.updatedAt=job.createdAt;job.status="QUEUED";job.phase="QUEUED";
        job.filename=(job.request.type.equals("MIXED")?"综合":job.request.type.equals("ADDRESS")?"地址":"账号")+"导出_"+DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneId.of("Asia/Shanghai")).format(Instant.now())+"_"+job.id.substring(0,8)+".zip";
        Files.createDirectories(directory(job.id));persist(job);jobs.put(job.id,job);
        try{job.future=executor.submit(()->run(job));}
        catch(RejectedExecutionException error){synchronized(job){job.status="FAILED";job.error="导出队列已满，请稍后重新创建任务";job.finishedAt=Instant.now().toString();persist(job);}}
        return view(job);
    }
    public Map<String,Object> list(String owner,int page,int size,String status) {
        int pageSize=Math.max(1,Math.min(100,size)),pageNumber=Math.max(1,page);
        var owned=jobs.values().stream().filter(job->job.owner.equals(owner)).toList();
        var filtered=owned.stream().filter(job->status==null || status.isBlank() || job.status.equals(status))
                .sorted(Comparator.comparing((StoredTask job)->job.createdAt).thenComparing(job->job.id).reversed()).toList();
        long start=Math.min(filtered.size(),(long)(pageNumber-1)*pageSize);
        return Map.of("rows",filtered.subList((int)start,(int)Math.min(filtered.size(),start+pageSize)).stream().map(this::view).toList(),
                "total",filtered.size(),"activeCount",owned.stream().filter(job->ACTIVE.contains(job.status)).count());
    }
    public Map<String,Object> get(String id,String owner){return view(owned(id,owner));}
    public Map<String,Object> cancel(String id,String owner) throws IOException {
        var job=owned(id,owner);synchronized(job){
            if(!ACTIVE.contains(job.status))throw new CustomException("该任务已经结束",409);
            job.cancelled=true;job.status=job.status.equals("QUEUED")?"CANCELLED":"CANCELLING";job.phase=job.status;
            if(job.status.equals("CANCELLED"))job.finishedAt=Instant.now().toString();
            if(job.future!=null)job.future.cancel(true);persist(job);return view(job);
        }
    }
    public void delete(String id,String owner) throws IOException {
        var job=owned(id,owner);synchronized(job){
            if(ACTIVE.contains(job.status))throw new CustomException("请先取消正在处理的导出任务",409);
            removeTree(directory(id));jobs.remove(id,job);tickets.entrySet().removeIf(entry->entry.getValue().id.equals(id));
        }
    }
    public String downloadTicket(String id,String owner) {
        var job=owned(id,owner);readyFile(job);
        tickets.entrySet().removeIf(entry->entry.getValue().expires<System.currentTimeMillis());
        String token=UUID.randomUUID().toString()+UUID.randomUUID().toString();
        tickets.put(token,new Ticket(id,System.currentTimeMillis()+300000));return token;
    }
    public Download openDownload(String id,String token) {
        if(token==null || token.isBlank())throw new CustomException("下载链接已失效，请在导出列表中重新点击下载",401);
        Ticket ticket=tickets.get(token);
        if(ticket==null || ticket.expires<System.currentTimeMillis() || !ticket.id.equals(id) || !tickets.remove(token,ticket))
            throw new CustomException("下载链接已失效，请在导出列表中重新点击下载",401);
        var job=jobs.get(id);if(job==null)throw new CustomException("导出文件不存在",404);
        return new Download(readyFile(job),job.filename);
    }
    private Path readyFile(StoredTask job) {
        Path file=directory(job.id).resolve("bundle.zip");
        if(!READY.contains(job.status) || !Files.isRegularFile(file))throw new CustomException("导出文件尚未生成或已不可用",409);
        return file;
    }
    private StoredTask owned(String id,String owner) {
        directory(id);var job=jobs.get(id);
        if(job==null || !job.owner.equals(owner))throw new CustomException("导出任务不存在",404);return job;
    }
    private void run(StoredTask job) {
        Path work=directory(job.id).resolve("work"),partial=directory(job.id).resolve("bundle.zip.part");
        boolean interrupted=false;
        try {
            synchronized(job){if(job.cancelled)return;job.status="RUNNING";job.phase="COLLECTING";writeState(job);}
            bundles.write(job.request,work,partial,new ExportProgress(){
                long lastSave;
                public void phase(String phase){synchronized(job){checkCancelled();job.phase=phase;writeState(job);}}
                public void record(String table,long count){synchronized(job){job.recordCounts.put(table,count);saveSometimes();}}
                public void media(long done,long total,long finished,long files){synchronized(job){job.processedBytes=done;job.totalBytes=total;job.finishedFiles=finished;job.totalFiles=files;saveSometimes();}}
                public void completed(Map<String,Long> counts,long unavailable,long external){synchronized(job){job.recordCounts=new LinkedHashMap<>(counts);job.unavailableFiles=unavailable;job.externalResources=external;}}
                public void checkCancelled(){if(job.cancelled || Thread.currentThread().isInterrupted())throw new CancellationException("Export cancelled");}
                private void saveSometimes(){checkCancelled();long now=System.nanoTime();if(now-lastSave>TimeUnit.MILLISECONDS.toNanos(500)){lastSave=now;writeState(job);}}
            });
            synchronized(job){
                if(job.cancelled || Thread.currentThread().isInterrupted())throw new CancellationException("Export cancelled");
                move(partial,directory(job.id).resolve("bundle.zip"));job.archiveSize=Files.size(directory(job.id).resolve("bundle.zip"));
                job.status=job.unavailableFiles>0 || job.externalResources>0?"READY_WITH_WARNINGS":"READY";job.phase="DONE";job.finishedAt=Instant.now().toString();persist(job);
            }
        }catch(Exception error) {
            interrupted=Thread.interrupted();
            synchronized(job){
                boolean cancelled=job.cancelled || error instanceof CancellationException || interrupted;
                job.status=cancelled?"CANCELLED":"FAILED";job.phase=job.status;job.finishedAt=Instant.now().toString();
                job.error=cancelled?null:error instanceof CustomException?error.getMessage():"数据整理或文件压缩失败，请检查原始文件、数据库及磁盘空间后重试";
                if(!cancelled)LOG.log(Level.WARNING,"导出任务失败 id="+job.id,error);
                writeState(job);
            }
        }finally {
            try{Files.deleteIfExists(partial);removeTree(work);}catch(IOException error){LOG.log(Level.WARNING,"导出临时文件清理失败 id="+job.id,error);}
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
    private Map<String,Object> view(StoredTask job) {
        synchronized(job){
            var result=new LinkedHashMap<String,Object>();result.put("id",job.id);result.put("request",job.request);result.put("status",job.status);result.put("phase",job.phase);
            result.put("createdAt",job.createdAt);result.put("updatedAt",job.updatedAt);result.put("finishedAt",job.finishedAt);result.put("filename",job.filename);
            result.put("archiveSize",job.archiveSize);result.put("recordCounts",new LinkedHashMap<>(job.recordCounts));result.put("processedBytes",job.processedBytes);result.put("totalBytes",job.totalBytes);
            result.put("finishedFiles",job.finishedFiles);result.put("totalFiles",job.totalFiles);result.put("unavailableFiles",job.unavailableFiles);result.put("externalResources",job.externalResources);result.put("error",job.error);
            Integer progress=null;
            if(READY.contains(job.status))progress=100;
            else if(job.phase.equals("PACKING") && job.totalBytes>0)progress=Math.min(99,(int)(100d*job.processedBytes/job.totalBytes));
            result.put("progress",progress);
            return result;
        }
    }
    private void persist(StoredTask job) throws IOException {
        job.updatedAt=Instant.now().toString();Path temp=directory(job.id).resolve("task.json.tmp");json.writeValue(temp.toFile(),job);move(temp,directory(job.id).resolve("task.json"));
    }
    private void writeState(StoredTask job){try{persist(job);}catch(IOException error){throw new UncheckedIOException(error);}}
    private Path directory(String id) {
        try{if(!UUID.fromString(id).toString().equals(id))throw new IllegalArgumentException();}
        catch(RuntimeException error){throw new CustomException("导出任务不存在",404);}
        return root.resolve(id);
    }
    private void recover() throws IOException {
        try(var directories=Files.list(root)){
            for(Path path:directories.filter(Files::isDirectory).toList()){
                Path state=path.resolve("task.json");if(!Files.isRegularFile(state))continue;
                try {
                    var job=json.readValue(state.toFile(),StoredTask.class);
                    if(job.owner==null || !directory(job.id).equals(path))continue;
                    if(ACTIVE.contains(job.status)){job.status="FAILED";job.phase="FAILED";job.error="服务重启导致任务中断，请重新创建导出任务";job.finishedAt=Instant.now().toString();persist(job);}
                    else if(READY.contains(job.status) && !Files.isRegularFile(path.resolve("bundle.zip"))){job.status="FAILED";job.phase="FAILED";job.error="导出文件已不存在，请重新导出";persist(job);}
                    Files.deleteIfExists(path.resolve("bundle.zip.part"));removeTree(path.resolve("work"));jobs.put(job.id,job);
                }catch(RuntimeException|IOException error){LOG.log(Level.WARNING,"导出任务状态恢复失败",error);}
            }
        }
    }
    private void removeTree(Path directory) throws IOException {
        Path checked=directory.toAbsolutePath().normalize();
        if(!checked.startsWith(root) || checked.equals(root))throw new IOException("Invalid export cleanup path");
        if(!Files.exists(checked))return;
        try(var files=Files.walk(checked)){for(Path file:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(file);}
    }
    private static void move(Path source,Path destination) throws IOException {
        try{Files.move(source,destination,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
        catch(AtomicMoveNotSupportedException error){Files.move(source,destination,StandardCopyOption.REPLACE_EXISTING);}
    }
    public record Download(Path path,String filename) { }
    private record Ticket(String id,long expires) { }
    public static class StoredTask {
        public String id,owner,createdAt,updatedAt,finishedAt,filename,error;
        public volatile String status,phase;
        public DataExportRequest request;public Long archiveSize;public long processedBytes,totalBytes,finishedFiles,totalFiles,unavailableFiles,externalResources;
        public Map<String,Long> recordCounts=new LinkedHashMap<>();
        @JsonIgnore public transient Future<?> future;
        @JsonIgnore public transient volatile boolean cancelled;
    }
}
