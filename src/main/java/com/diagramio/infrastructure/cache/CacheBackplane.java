package com.diagramio.infrastructure.cache;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.share.DiagramShare;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** Cổng đồng bộ L2 cache và thông báo invalidation liên instance (Noop ở chế độ DISABLED/LOCAL, Redis ở REDIS). */
public interface CacheBackplane {

    interface InvalidationListener {
        void onDiagramInvalidated(UUID diagramId);

        void onDiagramDeletedInvalidated(UUID diagramId);

        void onShareTokenInvalidated(String tokenHash);

        void onShareIdInvalidated(UUID shareId);

        void onAllSharesInvalidated();
    }

    record BackplaneStats(long l2Hits, long l2Misses, long invalidationsPublished,
                          long invalidationsReceived, long fallbacks) {}

    Optional<Diagram> getDiagram(UUID id);

    void putDiagram(UUID id, Diagram diagram, Duration ttl);

    void evictDiagram(UUID id);

    Optional<DiagramShare> getShare(String tokenHash, String rawToken);

    void putShare(String tokenHash, DiagramShare share, Duration ttl);

    void evictShare(String tokenHash);

    void onDiagramChanged(UUID id);

    void onDiagramDeleted(UUID id);

    void onShareChanged(String tokenHash);

    void onShareChangedById(UUID shareId);

    void onSharesChanged();

    void registerListener(InvalidationListener listener);

    BackplaneStats stats();

    boolean isHealthy();
}
