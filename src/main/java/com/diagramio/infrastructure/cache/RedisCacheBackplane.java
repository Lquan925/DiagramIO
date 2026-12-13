package com.diagramio.infrastructure.cache;

import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.share.DiagramShare;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Backplane L2 Redis + Redis Pub/Sub đồng bộ ReadCache giữa nhiều instance.
 * <p>Bảo mật & an toàn: không bao giờ lưu {@code shareToken} thô vào Redis, không dùng {@code KEYS/SCAN},
 * và fail-open về PostgreSQL khi Redis tạm thời gián đoạn.
 */
public final class RedisCacheBackplane implements CacheBackplane {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheBackplane.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final String channel;
    private final String keyPrefix;
    private final Duration shareSetTtl;
    private final String instanceId;
    private final AtomicLong l2Hits = new AtomicLong();
    private final AtomicLong l2Misses = new AtomicLong();
    private final AtomicLong invalidationsPublished = new AtomicLong();
    private final AtomicLong invalidationsReceived = new AtomicLong();
    private final AtomicLong fallbacks = new AtomicLong();
    private volatile InvalidationListener listener;

    public RedisCacheBackplane(StringRedisTemplate redis, ObjectMapper objectMapper, ReadCacheProperties properties) {
        this(redis, objectMapper, properties, UUID.randomUUID().toString());
    }

    RedisCacheBackplane(StringRedisTemplate redis,
                        ObjectMapper objectMapper,
                        ReadCacheProperties properties,
                        String instanceId) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.channel = Objects.requireNonNull(properties, "properties").redisChannel();
        this.keyPrefix = properties.redisKeyPrefix();
        this.shareSetTtl = properties.shareTtl().multipliedBy(2);
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
    }

    @Override
    public void registerListener(InvalidationListener listener) {
        this.listener = listener;
    }

    @Override
    public Optional<Diagram> getDiagram(UUID id) {
        try {
            String raw = redis.opsForValue().get(diagramKey(id));
            if (raw == null) {
                l2Misses.incrementAndGet();
                return Optional.empty();
            }
            CachedDiagram dto = objectMapper.readValue(raw, CachedDiagram.class);
            l2Hits.incrementAndGet();
            return Optional.of(dto.toDomain());
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis L2 diagram read fallback to DB: {}", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public void putDiagram(UUID id, Diagram diagram, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return;
        }
        try {
            String payload = objectMapper.writeValueAsString(CachedDiagram.fromDomain(diagram));
            redis.opsForValue().set(diagramKey(id), payload, ttl);
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis L2 diagram write ignored: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void evictDiagram(UUID id) {
        try {
            redis.delete(diagramKey(id));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis L2 diagram evict failed: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public Optional<DiagramShare> getShare(String tokenHash, String rawToken) {
        try {
            String raw = redis.opsForValue().get(shareKey(tokenHash));
            if (raw == null) {
                l2Misses.incrementAndGet();
                return Optional.empty();
            }
            CachedShare dto = objectMapper.readValue(raw, CachedShare.class);
            l2Hits.incrementAndGet();
            return Optional.of(dto.toDomain(rawToken));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis L2 share read fallback to DB: {}", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @Override
    public void putShare(String tokenHash, DiagramShare share, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return;
        }
        try {
            String payload = objectMapper.writeValueAsString(CachedShare.fromDomain(share));
            redis.opsForValue().set(shareKey(tokenHash), payload, ttl);
            redis.opsForValue().set(shareIdKey(share.getId()), tokenHash, ttl);
            String diagramShares = diagramSharesKey(share.getDiagramId());
            redis.opsForSet().add(diagramShares, tokenHash);
            redis.expire(diagramShares, shareSetTtl);
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis L2 share write ignored: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void evictShare(String tokenHash) {
        try {
            redis.delete(shareKey(tokenHash));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis L2 share evict failed: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void onDiagramChanged(UUID id) {
        try {
            redis.delete(diagramKey(id));
            publish(InvalidationEvent.diagramChanged(instanceId, id));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis invalidation onDiagramChanged failed: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void onDiagramDeleted(UUID id) {
        try {
            String setKey = diagramSharesKey(id);
            Set<String> tokenHashes = redis.opsForSet().members(setKey);
            List<String> keysToDelete = new ArrayList<>();
            keysToDelete.add(diagramKey(id));
            keysToDelete.add(setKey);
            if (tokenHashes != null) {
                for (String tokenHash : tokenHashes) {
                    keysToDelete.add(shareKey(tokenHash));
                }
            }
            redis.delete(keysToDelete);
            publish(InvalidationEvent.diagramDeleted(instanceId, id));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis invalidation onDiagramDeleted failed: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void onShareChanged(String tokenHash) {
        try {
            redis.delete(shareKey(tokenHash));
            publish(InvalidationEvent.shareChanged(instanceId, tokenHash));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis invalidation onShareChanged failed: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void onShareChangedById(UUID shareId) {
        try {
            String idKey = shareIdKey(shareId);
            String tokenHash = redis.opsForValue().get(idKey);
            if (tokenHash != null) {
                redis.delete(List.of(shareKey(tokenHash), idKey));
            } else {
                redis.delete(idKey);
            }
            publish(InvalidationEvent.shareChangedById(instanceId, shareId, tokenHash));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis invalidation onShareChangedById failed: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public void onSharesChanged() {
        try {
            publish(InvalidationEvent.sharesChanged(instanceId));
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Redis invalidation onSharesChanged failed: {}", ex.getClass().getSimpleName());
        }
    }

    /** Nhận bản tin Redis Pub/Sub (được gọi bởi MessageListenerAdapter hoặc unit test). */
    public void onMessage(String payload) {
        InvalidationListener current = this.listener;
        if (current == null || payload == null || payload.isBlank()) {
            return;
        }
        try {
            InvalidationEvent event = objectMapper.readValue(payload, InvalidationEvent.class);
            if (instanceId.equals(event.originInstanceId())) {
                return;
            }
            invalidationsReceived.incrementAndGet();
            switch (event.type()) {
                case DIAGRAM_CHANGED -> {
                    if (event.diagramId() != null) {
                        current.onDiagramInvalidated(event.diagramId());
                    }
                }
                case DIAGRAM_DELETED -> {
                    if (event.diagramId() != null) {
                        current.onDiagramDeletedInvalidated(event.diagramId());
                    }
                }
                case SHARE_CHANGED -> {
                    if (event.tokenHash() != null) {
                        current.onShareTokenInvalidated(event.tokenHash());
                    }
                }
                case SHARE_CHANGED_BY_ID -> {
                    if (event.tokenHash() != null) {
                        current.onShareTokenInvalidated(event.tokenHash());
                    }
                    if (event.shareId() != null) {
                        current.onShareIdInvalidated(event.shareId());
                    }
                }
                case SHARES_CHANGED -> current.onAllSharesInvalidated();
            }
        } catch (Exception ex) {
            fallbacks.incrementAndGet();
            log.warn("Failed to process Redis cache invalidation message: {}", ex.getClass().getSimpleName());
        }
    }

    @Override
    public BackplaneStats stats() {
        return new BackplaneStats(
                l2Hits.get(),
                l2Misses.get(),
                invalidationsPublished.get(),
                invalidationsReceived.get(),
                fallbacks.get());
    }

    @Override
    public boolean isHealthy() {
        try {
            String pong = redis.execute((RedisCallback<String>) connection -> connection.ping());
            return "PONG".equalsIgnoreCase(pong);
        } catch (Exception ex) {
            return false;
        }
    }

    private void publish(InvalidationEvent event) throws Exception {
        redis.convertAndSend(channel, objectMapper.writeValueAsString(event));
        invalidationsPublished.incrementAndGet();
    }

    private String diagramKey(UUID id) {
        return keyPrefix + "diagram:" + id;
    }

    private String shareKey(String tokenHash) {
        return keyPrefix + "share:" + tokenHash;
    }

    private String shareIdKey(UUID shareId) {
        return keyPrefix + "share-id:" + shareId;
    }

    private String diagramSharesKey(UUID diagramId) {
        return keyPrefix + "diagram-shares:" + diagramId;
    }

    enum EventType {
        DIAGRAM_CHANGED,
        DIAGRAM_DELETED,
        SHARE_CHANGED,
        SHARE_CHANGED_BY_ID,
        SHARES_CHANGED
    }

    record InvalidationEvent(EventType type, String originInstanceId, UUID diagramId, UUID shareId, String tokenHash) {
        static InvalidationEvent diagramChanged(String origin, UUID diagramId) {
            return new InvalidationEvent(EventType.DIAGRAM_CHANGED, origin, diagramId, null, null);
        }

        static InvalidationEvent diagramDeleted(String origin, UUID diagramId) {
            return new InvalidationEvent(EventType.DIAGRAM_DELETED, origin, diagramId, null, null);
        }

        static InvalidationEvent shareChanged(String origin, String tokenHash) {
            return new InvalidationEvent(EventType.SHARE_CHANGED, origin, null, null, tokenHash);
        }

        static InvalidationEvent shareChangedById(String origin, UUID shareId, String tokenHash) {
            return new InvalidationEvent(EventType.SHARE_CHANGED_BY_ID, origin, null, shareId, tokenHash);
        }

        static InvalidationEvent sharesChanged(String origin) {
            return new InvalidationEvent(EventType.SHARES_CHANGED, origin, null, null, null);
        }
    }

    record CachedDiagram(String id, String title, String diagramType, String dataJson, int version,
                         boolean isPublic, String ownerId, String updatedBy, String createdAt, String updatedAt) {
        static CachedDiagram fromDomain(Diagram d) {
            return new CachedDiagram(
                    d.getId().toString(),
                    d.getTitle(),
                    d.getDiagramType().name(),
                    d.getData().json(),
                    d.getVersion(),
                    d.isPublic(),
                    d.getOwnerId().toString(),
                    d.getUpdatedBy() == null ? null : d.getUpdatedBy().toString(),
                    d.getCreatedAt() == null ? null : d.getCreatedAt().toString(),
                    d.getUpdatedAt() == null ? null : d.getUpdatedAt().toString());
        }

        Diagram toDomain() {
            return new Diagram(
                    UUID.fromString(id),
                    title,
                    DiagramType.valueOf(diagramType),
                    DiagramData.fromStorage(dataJson),
                    version,
                    isPublic,
                    UUID.fromString(ownerId),
                    updatedBy == null ? null : UUID.fromString(updatedBy),
                    createdAt == null ? null : Instant.parse(createdAt),
                    updatedAt == null ? null : Instant.parse(updatedAt));
        }
    }

    /** Metadata của DiagramShare; cố ý không lưu shareToken gốc trong Redis. */
    record CachedShare(String id, String diagramId, String role, String createdAt, String expiresAt) {
        static CachedShare fromDomain(DiagramShare share) {
            return new CachedShare(
                    share.getId().toString(),
                    share.getDiagramId().toString(),
                    share.getRole().name(),
                    share.getCreatedAt().toString(),
                    share.getExpiresAt() == null ? null : share.getExpiresAt().toString());
        }

        DiagramShare toDomain(String rawToken) {
            return new DiagramShare(
                    UUID.fromString(id),
                    UUID.fromString(diagramId),
                    rawToken,
                    ShareRole.valueOf(role),
                    Instant.parse(createdAt),
                    expiresAt == null ? null : Instant.parse(expiresAt));
        }
    }
}
