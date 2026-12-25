package com.phone.module.controller;

import com.phone.common.annotation.Log;
import com.phone.common.enums.BusinessType;
import com.phone.common.utils.file.FileUtils;
import com.phone.module.service.DataExportService;
import com.phone.module.service.DataExportService.ExportArchive;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;

/** 人员/地址完整资料导出，沿用系统登录鉴权及导出操作日志。 */
@RestController
@RequestMapping("/module/export")
public class DataExportController {
    private final DataExportService exports;

    public DataExportController(DataExportService exports) {
        this.exports = exports;
    }

    @Log(title = "人员完整资料", businessType = BusinessType.EXPORT)
    @PostMapping("/person")
    public void person(@RequestParam(defaultValue = "") String douyinId, HttpServletResponse response) throws IOException {
        try (ExportArchive archive = exports.exportPerson(douyinId)) {
            download(archive, response);
        }
    }

    @Log(title = "地址完整资料", businessType = BusinessType.EXPORT)
    @PostMapping("/address")
    public void address(@RequestParam(defaultValue = "") String address, HttpServletResponse response) throws IOException {
        try (ExportArchive archive = exports.exportAddress(address)) {
            download(archive, response);
        }
    }

    private void download(ExportArchive archive, HttpServletResponse response) throws IOException {
        response.setContentType("application/zip");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Access-Control-Expose-Headers", "Content-Disposition");
        FileUtils.setAttachmentResponseHeader(response, archive.getFilename());
        response.setContentLengthLong(Files.size(archive.getPath()));
        Files.copy(archive.getPath(), response.getOutputStream());
        response.flushBuffer();
    }
}
