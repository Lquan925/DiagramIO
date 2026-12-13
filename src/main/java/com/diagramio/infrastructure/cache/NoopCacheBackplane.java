package com.diagramio.infrastructure.cache;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.share.DiagramShare;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** Cài đặt rỗng dùng cho chế độ {@code disabled} và {@code local} để không chạm tới Redis. */
public final class NoopCacheBackplane implements CacheBackplane {

    public static final NoopCacheBackplane INSTANCE = new NoopCacheBackplane();
    private static final BackplaneStats EMPTY_STATS = new BackplaneStats(0, 0, 0, 0, 0);

    private NoopCacheBackplane() {}

    @Override
    public Optional<Diagram> getDiagram(UUID id) {
        return Optional.empty();
    }

    @Override
    public void putDiagram(UUID id, Diagram diagram, Duration ttl) {}

    @Override
    public void evictDiagram(UUID id) {}

    @Override
    public Optional<DiagramShare> getShare(String tokenHash, String rawToken) {
        return Optional.empty();
    }

    @Override
    public void putShare(String tokenHash, DiagramShare share, Duration ttl) {}

    @Override
    public void evictShare(String tokenHash) {}

    @Override
    public void onDiagramChanged(UUID id) {}

    @Override
    public void onDiagramDeleted(UUID id) {}

    @Override
    public void onShareChanged(String tokenHash) {}

    @Override
    public void onShareChangedById(UUID shareId) {}

    @Override
    public void onSharesChanged() {}

    @Override
    public void registerListener(InvalidationListener listener) {}

    @Override
    public BackplaneStats stats() {
        return EMPTY_STATS;
    }

    @Override
    public boolean isHealthy() {
        return true;
    }
}
