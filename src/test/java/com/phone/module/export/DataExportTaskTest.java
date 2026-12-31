package com.phone.module.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.phone.common.exception.CustomException;
import com.phone.module.controller.DataExportTaskController;
import com.phone.module.domain.export.DataExportRequest;
import com.phone.module.service.export.*;
import com.phone.framework.web.exception.GlobalExceptionHandler;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import com.phone.common.core.domain.entity.SysUser;
import com.phone.common.core.domain.model.LoginUser;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DataExportTaskTest {
    @TempDir Path temporary;
    final ObjectMapper json=new ObjectMapper();Path output,privateRoot;JdbcTemplate jdbc;DataExportBundleService bundles;ThreadPoolTaskExecutor executor;
    @BeforeEach void setup() throws Exception {
        output=Files.createDirectory(temporary.resolve("output"));privateRoot=temporary.resolve("private-exports");
        var database=new JdbcDataSource();database.setURL("jdbc:h2:mem:jobs-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("export-schema.sql")).execute(database);jdbc=new JdbcTemplate(database);
        bundles=new DataExportBundleService(new ExportSourceReader(database),json,new DataSourceTransactionManager(database),output.toString());
        executor=new ThreadPoolTaskExecutor();executor.setCorePoolSize(1);executor.setMaxPoolSize(1);executor.setQueueCapacity(4);executor.initialize();
        jdbc.update("insert into account(douyin_id,dev_id,json_string) values('real.user','emulator-5554','{\"nickname\":\"已有资料\"}')");
    }
    @AfterEach void close(){executor.destroy();SecurityContextHolder.clearContext();jdbc.execute("shutdown");}
    @Test void completedZipPersistsAcrossRestartAndDownloadsRequireTheOwnerIssuedOneUseTicket() throws Exception {
        var service=service(bundles);String id=service.create(request(),"alice").get("id").toString();
        var finished=await(service,id);assertEquals("READY",finished.get("status"));assertEquals(100,finished.get("progress"));
        assertTrue((Long)finished.get("archiveSize")>0);assertTrue(((Map<?,?>)service.list("bob",1,10,"")).get("rows") instanceof List<?> rows && rows.isEmpty());
        assertEquals(404,assertThrows(CustomException.class,()->service.get(id,"bob")).getCode());
        assertEquals(401,assertThrows(CustomException.class,()->service.openDownload(id,"")).getCode());
        String ticket=service.downloadTicket(id,"alice");var download=service.openDownload(id,ticket);
        try(var zip=new ZipFile(download.path().toFile())){assertNotNull(zip.getEntry("data.json"));assertEquals(1,zip.size());}
        assertEquals(401,assertThrows(CustomException.class,()->service.openDownload(id,ticket)).getCode());
        var recovered=service(bundles);assertEquals("READY",recovered.get(id,"alice").get("status"));assertNotNull(recovered.downloadTicket(id,"alice"));
        assertFalse(download.path().startsWith(output));service.delete(id,"alice");assertFalse(Files.exists(download.path()));
        assertEquals(1,jdbc.queryForObject("select count(*) from account",Integer.class));
    }
    @Test void queueCancellationNeverCreatesAZipOrPretendsToFinish() throws Exception {
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        executor.execute(()->{started.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException error){Thread.currentThread().interrupt();}});
        assertTrue(started.await(2,TimeUnit.SECONDS));var service=service(bundles);String id=service.create(request(),"alice").get("id").toString();
        try {
            assertEquals("QUEUED",service.get(id,"alice").get("status"));var result=service.cancel(id,"alice");assertEquals("CANCELLED",result.get("status"));
            assertNull(result.get("progress"));assertNotNull(result.get("finishedAt"));assertFalse(Files.exists(privateRoot.resolve(id).resolve("bundle.zip")));
            assertEquals(409,assertThrows(CustomException.class,()->service.downloadTicket(id,"alice")).getCode());
        }finally{release.countDown();}
    }
    @Test void activeCancellationCleansPartialFilesAndPersistsTheCancelledState() throws Exception {
        var entered=new CountDownLatch(1);var fake=mock(DataExportBundleService.class);
        doAnswer(call->{Path work=call.getArgument(1),partial=call.getArgument(2);ExportProgress progress=call.getArgument(3);
            Files.createDirectories(work);Files.writeString(partial,"partial");Files.writeString(work.resolve("spool"),"temporary");
            progress.phase("PACKING");progress.media(25,100,0,1);entered.countDown();
            while(true){progress.checkCancelled();try{Thread.sleep(10);}catch(InterruptedException error){Thread.currentThread().interrupt();}}
        }).when(fake).write(any(),any(),any(),any());
        var service=service(fake);String id=service.create(request(),"alice").get("id").toString();assertTrue(entered.await(3,TimeUnit.SECONDS));
        assertEquals(25,service.get(id,"alice").get("progress"));assertEquals(409,assertThrows(CustomException.class,()->service.delete(id,"alice")).getCode());
        service.cancel(id,"alice");assertEquals("CANCELLED",await(service,id).get("status"));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(Files.exists(privateRoot.resolve(id).resolve("work")) && System.nanoTime()<deadline)Thread.sleep(10);
        assertFalse(Files.exists(privateRoot.resolve(id).resolve("bundle.zip.part")));assertFalse(Files.exists(privateRoot.resolve(id).resolve("work")));
        assertEquals("CANCELLED",service(bundles).get(id,"alice").get("status"));
    }
    @Test void restartMarksInterruptedJobsFailedWithoutAutomaticallyRunningThemAgain() throws Exception {
        String id=UUID.randomUUID().toString();Path directory=Files.createDirectories(privateRoot.resolve(id));
        var job=new DataExportTaskService.StoredTask();job.id=id;job.owner="alice";job.status="RUNNING";job.phase="PACKING";job.request=request();
        job.createdAt=java.time.Instant.now().toString();json.writeValue(directory.resolve("task.json").toFile(),job);
        Files.writeString(directory.resolve("bundle.zip.part"),"unfinished");
        var service=service(bundles);var result=service.get(id,"alice");assertEquals("FAILED",result.get("status"));assertTrue(result.get("error").toString().contains("重启"));
        assertFalse(Files.exists(directory.resolve("bundle.zip.part")));assertNull(result.get("archiveSize"));
    }
    @Test void aMissingSourceCreatesAFailedTaskWithoutADownloadableArchive() throws Exception {
        var service=service(bundles);var request=request();request.targets=List.of("not-collected");String id=service.create(request,"alice").get("id").toString();
        var result=await(service,id);assertEquals("FAILED",result.get("status"));assertTrue(result.get("error").toString().contains("没有找到"));
        assertNull(result.get("progress"));assertEquals(409,assertThrows(CustomException.class,()->service.downloadTicket(id,"alice")).getCode());
    }
    @Test void nativeHttpDownloadsUseTicketsAndDoNotExposeJobMetadataToAnonymousRequests() throws Exception {
        var service=service(bundles);var mvc=MockMvcBuilders.standaloneSetup(new DataExportTaskController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
        var user=new SysUser();user.setUserName("alice");SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new LoginUser(user,Set.of()),null,List.of()));
        var created=mvc.perform(post("/module/export/tasks").contentType("application/json").content(json.writeValueAsBytes(request())))
                .andExpect(jsonPath("$.code").value(200)).andReturn().getResponse();
        String id=json.readTree(created.getContentAsByteArray()).path("data").path("id").asText();await(service,id);
        var ticket=mvc.perform(post("/module/export/tasks/"+id+"/download-ticket")).andExpect(jsonPath("$.code").value(200)).andReturn().getResponse();
        String token=json.readTree(ticket.getContentAsByteArray()).path("data").path("ticket").asText();SecurityContextHolder.clearContext();
        var downloaded=mvc.perform(get("/module/export/tasks/"+id+"/file").param("ticket",token)).andExpect(content().contentType("application/zip"))
                .andExpect(header().exists("Content-Disposition")).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        assertEquals(downloaded.getContentAsByteArray().length,downloaded.getContentLengthLong());
        mvc.perform(get("/module/export/tasks/"+id+"/file")).andExpect(jsonPath("$.code").value(401)).andExpect(header().doesNotExist("Content-Disposition"));
        mvc.perform(get("/module/export/tasks")).andExpect(jsonPath("$.code").value(401));
    }
    @Test void publiclyServedExportDirectoriesAreRejected() {
        assertThrows(IllegalArgumentException.class,()->new DataExportTaskService(bundles,json,executor,output.toString(),output.resolve("exports").toString()));
    }
    private DataExportTaskService service(DataExportBundleService bundles) throws Exception{return new DataExportTaskService(bundles,json,executor,output.toString(),privateRoot.toString());}
    private DataExportRequest request(){var request=new DataExportRequest();request.targets=List.of("real.user");request.contents=Set.of("PERSONAL_INFO");return request;}
    private Map<String,Object> await(DataExportTaskService service,String id) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);Map<String,Object> state;
        do{state=service.get(id,"alice");if(!Set.of("QUEUED","RUNNING","CANCELLING").contains(state.get("status")))return state;Thread.sleep(10);}while(System.nanoTime()<deadline);
        throw new AssertionError("Export did not finish: "+state);
    }
}
