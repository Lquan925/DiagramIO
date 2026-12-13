package com.diagramio.domain.export;

import java.util.Optional;
import java.util.UUID;

/** Port lưu trạng thái export job; dùng chung cho worker và API tra kết quả. */
public interface ExportJobRepository {

    void insert(ExportJob pendingJob);

    Optional<ExportJob> findById(UUID jobId);

    boolean replace(ExportJob expected, ExportJob replacement);
}
