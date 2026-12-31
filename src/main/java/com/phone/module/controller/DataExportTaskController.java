package com.phone.module.controller;

import com.phone.common.annotation.Log;
import com.phone.common.core.domain.AjaxResult;
import com.phone.common.enums.BusinessType;
import com.phone.common.utils.SecurityUtils;
import com.phone.common.utils.file.FileUtils;
import com.phone.module.domain.export.DataExportRequest;
import com.phone.module.service.export.DataExportTaskService;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.channels.*;
import java.nio.file.StandardOpenOption;
import java.util.Map;

@RestController
@RequestMapping("/module/export/tasks")
public class DataExportTaskController {
    private final DataExportTaskService exports;
    public DataExportTaskController(DataExportTaskService exports){this.exports=exports;}
    @GetMapping public AjaxResult list(@RequestParam(defaultValue="1") int pageNum,@RequestParam(defaultValue="10") int pageSize,@RequestParam(defaultValue="") String status) {
        return AjaxResult.success(exports.list(SecurityUtils.getUsername(),pageNum,pageSize,status));
    }
    @PostMapping @Log(title="创建数据导出",businessType=BusinessType.EXPORT)
    public AjaxResult create(@RequestBody(required=false) DataExportRequest request) throws IOException {return AjaxResult.success(exports.create(request,SecurityUtils.getUsername()));}
    @GetMapping("/{id}") public AjaxResult get(@PathVariable String id){return AjaxResult.success(exports.get(id,SecurityUtils.getUsername()));}
    @PostMapping("/{id}/cancel") @Log(title="取消数据导出",businessType=BusinessType.UPDATE)
    public AjaxResult cancel(@PathVariable String id) throws IOException {return AjaxResult.success(exports.cancel(id,SecurityUtils.getUsername()));}
    @DeleteMapping("/{id}") @Log(title="删除数据导出",businessType=BusinessType.DELETE)
    public AjaxResult delete(@PathVariable String id) throws IOException {exports.delete(id,SecurityUtils.getUsername());return AjaxResult.success();}
    @PostMapping("/{id}/download-ticket") public AjaxResult ticket(@PathVariable String id){return AjaxResult.success(Map.of("ticket",exports.downloadTicket(id,SecurityUtils.getUsername())));}
    /** A short-lived single-use ticket allows native browser downloads without loading a large ZIP into JS memory. */
    @GetMapping("/{id}/file") public void file(@PathVariable String id,@RequestParam(defaultValue="") String ticket,HttpServletResponse response) throws IOException {
        var archive=exports.openDownload(id,ticket);
        try(var file=FileChannel.open(archive.path(),StandardOpenOption.READ);var input=Channels.newInputStream(file)) {
            response.setContentType("application/zip");response.setHeader("Cache-Control","no-store");
            response.setHeader("X-Content-Type-Options","nosniff");FileUtils.setAttachmentResponseHeader(response,archive.filename());
            response.setContentLengthLong(file.size());response.setBufferSize(65536);input.transferTo(response.getOutputStream());response.flushBuffer();
        }
    }
}
