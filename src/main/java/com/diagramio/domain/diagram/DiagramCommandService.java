package com.diagramio.domain.diagram;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Xử lý phía Ghi (CQRS Command Side) cho sơ đồ: tạo mới, cập nhật có khóa lạc quan (@Version), và xóa.
 * Hoàn toàn tách biệt khỏi các truy vấn danh sách/tìm kiếm/phân trang và không phụ thuộc framework.
 */
public class DiagramCommandService {

    private final DiagramCommandRepository repository;
    private final DiagramAccess access;
    private final Clock clock;

    public DiagramCommandService(DiagramCommandRepository repository) {
        this(repository, Clock.systemUTC());
    }

    public DiagramCommandService(DiagramCommandRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.access = new DiagramAccess(repository);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public Diagram createDiagram(CreateDiagramCommand command) {
        if (command == null) {
            throw new InvalidInputException("CreateDiagramCommand is required");
        }
        Diagram diagram = new Diagram();
        diagram.setTitle(command.title());
        diagram.setDiagramType(command.diagramType());
        diagram.setOwnerId(command.ownerId());
        return createDiagram(diagram);
    }

    public Diagram createDiagram(Diagram diagram) {
        if (diagram == null) {
            throw new InvalidInputException("Diagram is required");
        }
        requireType(diagram.getDiagramType());
        if (diagram.getData() == null) {
            diagram.setData(DiagramData.EMPTY);
        }

        Instant now = clock.instant();
        diagram.setVersion(1);
        diagram.setPublic(false);
        diagram.setCreatedAt(now);
        diagram.setUpdatedAt(now);
        return repository.save(diagram);
    }

    public Diagram updateDiagram(UpdateDiagramCommand command) {
        if (command == null) {
            throw new InvalidInputException("UpdateDiagramCommand is required");
        }
        return updateDiagram(
                command.diagramId(),
                command.title(),
                command.diagramType(),
                command.data(),
                command.isPublic(),
                command.caller(),
                command.expectedVersion());
    }

    /**
     * Owner hoặc người cầm link edit được sửa. Chỉ owner được đổi trạng thái công khai;
     * người sửa qua link gửi isPublic khác thì giữ nguyên giá trị cũ.
     * updatedBy là người đăng nhập, NULL nếu sửa qua link mà không đăng nhập.
     */
    public Diagram updateDiagram(UUID id, String title, DiagramType diagramType, DiagramData data,
                                 boolean isPublic, Caller caller, Integer requestVersion) {
        if (id == null) {
            throw new InvalidInputException("Diagram id is required");
        }
        Diagram current = access.require(id, caller, Permission.EDIT);
        checkVersion(id, requestVersion, current.getVersion());
        requireType(diagramType);
        if (data == null) {
            throw new InvalidInputException("data must be valid JSON");
        }

        Instant now = clock.instant();
        current.updateMetadata(title, diagramType, caller.userId(), now);
        current.replaceContent(data, caller.userId(), now);
        if (Permission.MANAGE.isGrantedTo(caller, current)) {
            current.setPublic(isPublic);
        }
        return repository.save(current);
    }

    public void deleteDiagram(DeleteDiagramCommand command) {
        if (command == null) {
            throw new InvalidInputException("DeleteDiagramCommand is required");
        }
        deleteDiagram(command.diagramId(), command.caller());
    }

    public void deleteDiagram(UUID id, Caller caller) {
        access.require(id, caller, Permission.MANAGE);
        repository.deleteById(id);
    }

    private void checkVersion(UUID id, Integer requestedVersion, Integer currentVersion) {
        if (requestedVersion == null || currentVersion == null || !requestedVersion.equals(currentVersion)) {
            throw new OptimisticLockConflictException(id, requestedVersion, currentVersion);
        }
    }

    private void requireType(DiagramType diagramType) {
        if (diagramType == null) {
            throw new InvalidInputException("diagramType must be UML or ERD");
        }
    }
}
