package com.diagramio.domain.diagram;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.exception.InvalidInputException;
import java.util.Objects;
import java.util.UUID;

/**
 * Xử lý phía Đọc (CQRS Query Side) cho sơ đồ: xem chi tiết và liệt kê/tìm kiếm phân trang (offset & keyset cursor).
 * Chỉ phụ thuộc vào {@link DiagramQueryRepository} (read-only), không thể làm thay đổi trạng thái dữ liệu.
 */
public class DiagramQueryService {

    public static final int MAX_PAGE_SIZE = 100;

    private final DiagramQueryRepository repository;
    private final DiagramAccess access;

    public DiagramQueryService(DiagramQueryRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.access = new DiagramAccess(repository);
    }

    public Diagram getDiagramById(UUID id, Caller caller) {
        return access.require(id, caller, Permission.VIEW);
    }

    public DiagramPage getDiagramsByOwner(OwnerDiagramsQuery query) {
        if (query == null) {
            throw new InvalidInputException("OwnerDiagramsQuery is required");
        }
        return getDiagramsByOwner(query.ownerId(), query.diagramType(), query.title(), query.page(), query.size());
    }

    /** diagramType null = mọi loại. */
    public DiagramPage getDiagramsByOwner(UUID ownerId, DiagramType diagramType, String title,
                                          int page, int size) {
        validatePage(page, size);
        return repository.findByOwnerId(ownerId, diagramType, normalizeFilter(title), page, size);
    }

    public DiagramPage getPublicDiagrams(PublicDiagramsQuery query) {
        if (query == null) {
            throw new InvalidInputException("PublicDiagramsQuery is required");
        }
        return getPublicDiagrams(query.page(), query.size());
    }

    public DiagramPage getPublicDiagrams(int page, int size) {
        validatePage(page, size);
        return repository.findPublicDiagrams(page, size);
    }

    public DiagramCursorPage getDiagramsByOwnerCursor(OwnerDiagramsCursorQuery query) {
        if (query == null) {
            throw new InvalidInputException("OwnerDiagramsCursorQuery is required");
        }
        return getDiagramsByOwnerCursor(query.ownerId(), query.diagramType(), query.title(), query.cursor(), query.size());
    }

    /** Phân trang theo con trỏ cho sơ đồ của tôi; tránh chi phí OFFSET và count(*). */
    public DiagramCursorPage getDiagramsByOwnerCursor(UUID ownerId, DiagramType diagramType, String title,
                                                      DiagramCursor cursor, int size) {
        validateSize(size);
        return repository.findByOwnerIdCursor(ownerId, diagramType, normalizeFilter(title), cursor, size);
    }

    public DiagramCursorPage getPublicDiagramsCursor(PublicDiagramsCursorQuery query) {
        if (query == null) {
            throw new InvalidInputException("PublicDiagramsCursorQuery is required");
        }
        return getPublicDiagramsCursor(query.cursor(), query.size());
    }

    /** Phân trang theo con trỏ cho sơ đồ công khai; tránh chi phí OFFSET và count(*). */
    public DiagramCursorPage getPublicDiagramsCursor(DiagramCursor cursor, int size) {
        validateSize(size);
        return repository.findPublicDiagramsCursor(cursor, size);
    }

    private void validatePage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidInputException("page must be non-negative and size must be between 1 and " + MAX_PAGE_SIZE);
        }
    }

    private void validateSize(int size) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidInputException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
    }

    private String normalizeFilter(String value) {
        return value == null || value.isBlank() ? "" : value.trim();
    }
}
