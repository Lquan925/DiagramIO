package com.diagramio.domain.version;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.diagram.DiagramQueryRepository;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.NotFoundException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Xử lý phía Đọc (CQRS Query Side) cho lịch sử phiên bản sơ đồ: liệt kê trang metadata và xem chi tiết snapshot.
 * Chỉ phụ thuộc các cổng đọc, không mở transaction ghi và không thể làm thay đổi trạng thái dữ liệu.
 */
public class DiagramVersionQueryService {

    public static final int MAX_PAGE_SIZE = 100;

    private final DiagramAccess access;
    private final DiagramVersionQueryRepository versionRepository;

    public DiagramVersionQueryService(DiagramQueryRepository diagramRepository,
                                      DiagramVersionQueryRepository versionRepository) {
        Objects.requireNonNull(diagramRepository, "diagramRepository must not be null");
        this.access = new DiagramAccess(diagramRepository);
        this.versionRepository = Objects.requireNonNull(versionRepository, "versionRepository must not be null");
    }

    public VersionHistoryPage listVersions(VersionHistoryQuery query) {
        if (query == null) {
            throw new InvalidInputException("VersionHistoryQuery is required");
        }
        return listVersions(query.diagramId(), query.caller(), query.page(), query.size());
    }

    public VersionHistoryPage listVersions(UUID diagramId, Caller caller, int page, int size) {
        access.require(diagramId, caller, Permission.VIEW_HISTORY);
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidInputException("page must be >= 0 and size must be between 1 and " + MAX_PAGE_SIZE);
        }
        long total = versionRepository.countByDiagramId(diagramId);
        var content = (long) page * size >= total ? List.<DiagramVersionSummary>of()
                : versionRepository.findByDiagramId(diagramId, page, size);
        return new VersionHistoryPage(content, page, size, total);
    }

    public DiagramVersion getVersion(VersionDetailQuery query) {
        if (query == null) {
            throw new InvalidInputException("VersionDetailQuery is required");
        }
        return getVersion(query.diagramId(), query.versionId(), query.caller());
    }

    public DiagramVersion getVersion(UUID diagramId, UUID versionId, Caller caller) {
        access.require(diagramId, caller, Permission.VIEW_HISTORY);
        return versionRepository.findByIdAndDiagramId(versionId, diagramId)
                .orElseThrow(() -> new NotFoundException("Version not found: " + versionId));
    }
}
