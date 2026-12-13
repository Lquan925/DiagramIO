package com.diagramio.domain.version;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.NotFoundException;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Xử lý phía Ghi (CQRS Command Side) cho phiên bản sơ đồ: tạo snapshot bất biến mới và khôi phục phiên bản.
 * Hoàn toàn tách biệt khỏi truy vấn phân trang lịch sử và không phụ thuộc framework.
 */
public class DiagramVersionCommandService {

    public static final int MAX_NOTE_LENGTH = 255;

    private final DiagramCommandRepository diagramRepository;
    private final DiagramAccess access;
    private final DiagramVersionCommandRepository versionRepository;
    private final TransactionRunner transactionRunner;
    private final Clock clock;

    public DiagramVersionCommandService(DiagramCommandRepository diagramRepository,
                                        DiagramVersionCommandRepository versionRepository,
                                        TransactionRunner transactionRunner,
                                        Clock clock) {
        this.diagramRepository = Objects.requireNonNull(diagramRepository, "diagramRepository must not be null");
        this.access = new DiagramAccess(this.diagramRepository);
        this.versionRepository = Objects.requireNonNull(versionRepository, "versionRepository must not be null");
        this.transactionRunner = Objects.requireNonNull(transactionRunner, "transactionRunner must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public DiagramVersion createVersion(CreateVersionCommand command) {
        if (command == null) {
            throw new InvalidInputException("CreateVersionCommand is required");
        }
        return createVersion(command.diagramId(), command.note(), command.expectedVersion(), command.caller());
    }

    /**
     * expectedVersion (không bắt buộc) là version sơ đồ mà client đang thấy, ví dụ version vừa nhận
     * sau khi PUT. Nếu người khác đã sửa chen vào giữa hai lần gọi thì trả 409 thay vì chụp nhầm
     * nội dung của họ. Kiểm tra sau khi khóa dòng nên không ai chen được giữa lúc so và lúc chụp.
     */
    public DiagramVersion createVersion(UUID diagramId, String note, Integer expectedVersion, Caller caller) {
        if (note != null && note.length() > MAX_NOTE_LENGTH) {
            throw new InvalidInputException("note must not exceed " + MAX_NOTE_LENGTH + " characters");
        }
        return transactionRunner.inTransaction(() -> {
            versionRepository.lockDiagram(diagramId);
            Diagram diagram = access.require(diagramId, caller, Permission.EDIT);
            if (expectedVersion != null && !expectedVersion.equals(diagram.getVersion())) {
                throw new OptimisticLockConflictException(diagramId, expectedVersion, diagram.getVersion());
            }
            return snapshot(diagram, note, caller);
        });
    }

    public RestoreResult restore(RestoreVersionCommand command) {
        if (command == null) {
            throw new InvalidInputException("RestoreVersionCommand is required");
        }
        return restore(command.diagramId(), command.versionId(), command.expectedVersion(), command.caller());
    }

    /**
     * Sao lưu trạng thái hiện tại thành một snapshot, rồi chép dữ liệu của phiên bản được chọn
     * vào sơ đồ. Cả hai bước nằm trong cùng một transaction. Version của sơ đồ được tầng
     * persistence (@Version) kiểm tra và tăng lên 1, giống luồng cập nhật sơ đồ.
     * expectedVersion được so sau khi khóa dòng và kiểm tra quyền, trước khi tạo backup.
     */
    public RestoreResult restore(UUID diagramId, UUID versionId, int expectedVersion, Caller caller) {
        return transactionRunner.inTransaction(() -> {
            versionRepository.lockDiagram(diagramId);
            Diagram diagram = access.require(diagramId, caller, Permission.EDIT);
            if (expectedVersion != diagram.getVersion()) {
                throw new OptimisticLockConflictException(diagramId, expectedVersion, diagram.getVersion());
            }
            DiagramVersion target = findVersion(diagramId, versionId);

            DiagramVersion backup = snapshot(diagram,
                    "Auto backup before restoring version " + target.versionNumber(), caller);

            diagram.replaceContent(target.data(), caller.userId(), Instant.now(clock));
            Diagram restored = diagramRepository.save(diagram);
            return new RestoreResult(restored, backup);
        });
    }

    private DiagramVersion snapshot(Diagram diagram, String note, Caller caller) {
        int nextNumber = versionRepository.maxVersionNumber(diagram.getId()) + 1;
        DiagramVersion version = new DiagramVersion(UUID.randomUUID(), diagram.getId(), nextNumber,
                diagram.getData(), note, caller.userId(), Instant.now(clock));
        return versionRepository.save(version);
    }

    private DiagramVersion findVersion(UUID diagramId, UUID versionId) {
        return versionRepository.findByIdAndDiagramId(versionId, diagramId)
                .orElseThrow(() -> new NotFoundException("Version not found: " + versionId));
    }
}
