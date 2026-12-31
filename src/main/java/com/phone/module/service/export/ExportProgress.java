package com.phone.module.service.export;

import java.util.Map;

public interface ExportProgress {
    void phase(String phase);
    void record(String table,long count);
    void media(long processed,long total,long finished,long files);
    void completed(Map<String,Long> counts,long unavailable,long external);
    void checkCancelled();
}
