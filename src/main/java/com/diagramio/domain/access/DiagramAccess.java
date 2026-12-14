package com.diagramio.domain.access;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.diagram.DiagramQueryRepository;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.exception.DiagramNotFoundException;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.UnauthorizedException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Một chỗ duy nhất trả lời "sơ đồ có tồn tại không và người gọi có quyền không" cho mọi module,
 * để sơ đồ, phiên bản và chia sẻ trả cùng mã lỗi:
 * <ul>
 *   <li>không có sơ đồ: 404;</li>
 *   <li>bị từ chối và người gọi không có tài khoản lẫn link của sơ đồ này: 401 (đăng nhập có thể đổi kết quả);</li>
 *   <li>bị từ chối khi đã biết người gọi (có tài khoản, hoặc link view mà đòi sửa): 403.</li>
 * </ul>
 */
public class DiagramAccess {

    private final Function<UUID, Optional<Diagram>> diagramFinder;

    public DiagramAccess(DiagramRepository diagramRepository) {
        this(Objects.requireNonNull(diagramRepository, "diagramRepository must not be null")::findById);
    }

    public DiagramAccess(DiagramCommandRepository commandRepository) {
        this(Objects.requireNonNull(commandRepository, "commandRepository must not be null")::findById);
    }

    public DiagramAccess(DiagramQueryRepository queryRepository) {
        this(Objects.requireNonNull(queryRepository, "queryRepository must not be null")::findById);
    }

    private DiagramAccess(Function<UUID, Optional<Diagram>> diagramFinder) {
        this.diagramFinder = Objects.requireNonNull(diagramFinder, "diagramFinder must not be null");
    }

    /** Dedicated lookup for operations that need ACL metadata, not diagram content.
     * The supplied lookup must read current permissions; it must not use stale cached ACLs.
     */
    public static DiagramAccess usingLookup(Function<UUID, Optional<Diagram>> lookup) {
        return new DiagramAccess(lookup);
    }

    /** Đọc sơ đồ và kiểm tra quyền; trả về sơ đồ nếu được phép. */
    public Diagram require(UUID diagramId, Caller caller, Permission permission) {
        if (diagramId == null) {
            throw new DiagramNotFoundException("Diagram not found");
        }
        Diagram diagram = diagramFinder.apply(diagramId)
                .orElseThrow(() -> new DiagramNotFoundException("Diagram not found: " + diagramId));
        check(diagram, caller, permission);
        return diagram;
    }

    /** Kiểm tra quyền trên sơ đồ đã đọc sẵn. */
    public void check(Diagram diagram, Caller caller, Permission permission) {
        if (permission.isGrantedTo(caller, diagram)) {
            return;
        }
        if (!caller.hasIdentityFor(diagram)) {
            throw new UnauthorizedException("Authentication required");
        }
        throw new ForbiddenException(permission.deniedMessage());
    }
}
