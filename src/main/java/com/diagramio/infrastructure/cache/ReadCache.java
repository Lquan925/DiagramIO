package com.diagramio.infrastructure.cache;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.share.DiagramShare;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class ReadCache {

    private static final int MAX_LOAD_ATTEMPTS = 2;

    private final boolean enabled;
    private final Clock clock;
    private final Cache<UUID, Diagram> diagrams;
    private final Cache<String, DiagramShare> shares;
    private final Object monitor = new Object();
    private final Map<UUID, InFlightLoad<Diagram>> activeDiagrams = new HashMap<>();
    private final Map<String, InFlightLoad<DiagramShare>> activeShares = new HashMap<>();

    public ReadCache(ReadCacheProperties properties, Clock clock, Ticker ticker) {
        this.enabled = properties.mode() == ReadCacheProperties.Mode.LOCAL;
        this.clock = clock;
        this.diagrams = Caffeine.newBuilder()
                .maximumWeight(properties.diagramMaxWeightBytes())
                .weigher((UUID id, Diagram diagram) -> {
                    int dataLen = diagram.getData() == null ? 0 : diagram.getData().json().length();
                    int titleLen = diagram.getTitle() == null ? 0 : diagram.getTitle().length();
                    return 512 + 2 * dataLen + 2 * titleLen;
                })
                .expireAfterWrite(properties.diagramTtl())
                .ticker(ticker)
                .recordStats()
                .build();
        this.shares = Caffeine.newBuilder()
                .maximumSize(properties.shareMaxEntries())
                .expireAfter(new Expiry<String, DiagramShare>() {
                    @Override
                    public long expireAfterCreate(String key, DiagramShare value, long currentTime) {
                        if (value.getExpiresAt() == null) {
                            return properties.shareTtl().toNanos();
                        }
                        Duration remaining = Duration.between(clock.instant(), value.getExpiresAt());
                        return remaining.isNegative() ? 0
                                : remaining.compareTo(properties.shareTtl()) < 0
                                ? remaining.toNanos() : properties.shareTtl().toNanos();
                    }

                    @Override
                    public long expireAfterUpdate(String key, DiagramShare value, long currentTime, long currentDuration) {
                        return expireAfterCreate(key, value, currentTime);
                    }

                    @Override
                    public long expireAfterRead(String key, DiagramShare value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .ticker(ticker)
                .recordStats()
                .build();
    }

    public Optional<Diagram> findDiagram(UUID id, Supplier<Optional<Diagram>> loader) {
        return load(diagrams, activeDiagrams, id, () -> loader.get().map(ReadCache::copy),
                (flight, loaded) -> flight.invalidated).map(ReadCache::copy);
    }

    public Optional<DiagramShare> findShare(String token, Supplier<Optional<DiagramShare>> loader) {
        String key = tokenKey(token);
        Optional<DiagramShare> share = load(shares, activeShares, key,
                () -> loader.get().filter(value -> !value.isExpired(clock.instant())),
                ReadCache::isShareLoadInvalidated);
        if (share.isPresent() && share.get().isExpired(clock.instant())) {
            synchronized (monitor) {
                shares.invalidate(key);
            }
            return Optional.empty();
        }
        return share;
    }

    private <K, V> Optional<V> load(Cache<K, V> cache, Map<K, InFlightLoad<V>> activeLoads, K key,
                                    Supplier<Optional<V>> loader,
                                    BiPredicate<InFlightLoad<V>, Optional<V>> isInvalidated) {
        // Locked snapshot/restore reads must observe the database, not an earlier cached version.
        if (!enabled || TransactionSynchronizationManager.isActualTransactionActive()) {
            return loader.get();
        }
        for (int attempt = 1; attempt <= MAX_LOAD_ATTEMPTS; attempt++) {
            InFlightLoad<V> flight;
            boolean leader;
            synchronized (monitor) {
                V cached = cache.getIfPresent(key);
                if (cached != null) {
                    return Optional.of(cached);
                }
                InFlightLoad<V> existing = activeLoads.get(key);
                if (existing != null) {
                    flight = existing;
                    leader = false;
                } else {
                    flight = new InFlightLoad<>();
                    activeLoads.put(key, flight);
                    leader = true;
                }
            }
            LoadOutcome<V> outcome;
            if (leader) {
                Optional<V> loaded;
                try {
                    loaded = loader.get();
                } catch (RuntimeException | Error ex) {
                    synchronized (monitor) {
                        activeLoads.remove(key, flight);
                    }
                    flight.future.completeExceptionally(ex);
                    throw ex;
                }
                synchronized (monitor) {
                    activeLoads.remove(key, flight);
                    // A write completed while the SELECT was in flight; never publish stale data.
                    boolean stale = isInvalidated.test(flight, loaded);
                    if (!stale) {
                        loaded.ifPresent(value -> cache.put(key, value));
                    }
                    outcome = new LoadOutcome<>(loaded, stale);
                }
                flight.future.complete(outcome);
            } else {
                outcome = awaitFlight(flight);
            }
            if (!outcome.invalidated() || attempt == MAX_LOAD_ATTEMPTS) {
                return outcome.value();
            }
        }
        throw new IllegalStateException("Unreachable");
    }

    private static <V> LoadOutcome<V> awaitFlight(InFlightLoad<V> flight) {
        try {
            return flight.future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for cache load", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Cache load failed", cause);
        }
    }

    public void diagramChanged(UUID id) {
        afterCommit(() -> {
            synchronized (monitor) {
                diagrams.invalidate(id);
                invalidateActiveKey(activeDiagrams, id);
            }
        });
    }

    public void diagramDeleted(UUID id) {
        afterCommit(() -> {
            synchronized (monitor) {
                diagrams.invalidate(id);
                invalidateActiveKey(activeDiagrams, id);
                invalidateSharesMatching(share -> id.equals(share.getDiagramId()));
                activeShares.values().forEach(flight -> flight.markDiagramIdInvalidated(id));
            }
        });
    }

    public void shareChanged(String token) {
        String key = tokenKey(token);
        afterCommit(() -> {
            synchronized (monitor) {
                shares.invalidate(key);
                invalidateActiveKey(activeShares, key);
            }
        });
    }

    public void shareChangedById(UUID shareId) {
        afterCommit(() -> {
            synchronized (monitor) {
                invalidateSharesMatching(share -> shareId.equals(share.getId()));
                activeShares.values().forEach(flight -> flight.markShareIdInvalidated(shareId));
            }
        });
    }

    public void sharesChanged() {
        afterCommit(() -> {
            synchronized (monitor) {
                shares.invalidateAll();
                invalidateAllActive(activeShares);
            }
        });
    }

    private void invalidateSharesMatching(Predicate<DiagramShare> predicate) {
        List<String> keysToInvalidate = new ArrayList<>();
        for (Map.Entry<String, DiagramShare> entry : shares.asMap().entrySet()) {
            if (predicate.test(entry.getValue())) {
                keysToInvalidate.add(entry.getKey());
            }
        }
        if (!keysToInvalidate.isEmpty()) {
            shares.invalidateAll(keysToInvalidate);
        }
    }

    private static <K, V> void invalidateActiveKey(Map<K, InFlightLoad<V>> map, K key) {
        InFlightLoad<V> flight = map.remove(key);
        if (flight != null) {
            flight.invalidated = true;
        }
    }

    private static <K, V> void invalidateAllActive(Map<K, InFlightLoad<V>> map) {
        for (InFlightLoad<V> flight : map.values()) {
            flight.invalidated = true;
        }
        map.clear();
    }

    private static boolean isShareLoadInvalidated(InFlightLoad<DiagramShare> flight, Optional<DiagramShare> loaded) {
        if (flight.invalidated) {
            return true;
        }
        if (loaded.isEmpty()) {
            return false;
        }
        DiagramShare share = loaded.get();
        return (flight.invalidatedShareIds != null && flight.invalidatedShareIds.contains(share.getId()))
                || (flight.invalidatedDiagramIds != null && flight.invalidatedDiagramIds.contains(share.getDiagramId()));
    }

    private record LoadOutcome<V>(Optional<V> value, boolean invalidated) {
    }

    private static final class InFlightLoad<V> {
        final CompletableFuture<LoadOutcome<V>> future = new CompletableFuture<>();
        boolean invalidated;
        Set<UUID> invalidatedShareIds;
        Set<UUID> invalidatedDiagramIds;

        void markShareIdInvalidated(UUID shareId) {
            if (invalidatedShareIds == null) {
                invalidatedShareIds = new HashSet<>();
            }
            invalidatedShareIds.add(shareId);
        }

        void markDiagramIdInvalidated(UUID diagramId) {
            if (invalidatedDiagramIds == null) {
                invalidatedDiagramIds = new HashSet<>();
            }
            invalidatedDiagramIds.add(diagramId);
        }
    }

    private void afterCommit(Runnable invalidation) {
        if (!enabled) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidation.run();
                }
            });
        } else {
            invalidation.run();
        }
    }

    public CacheStats diagramStats() {
        return diagrams.stats();
    }

    public CacheStats shareStats() {
        return shares.stats();
    }

    private static Diagram copy(Diagram diagram) {
        return new Diagram(diagram.getId(), diagram.getTitle(), diagram.getDiagramType(), diagram.getData(),
                diagram.getVersion(), diagram.isPublic(), diagram.getOwnerId(), diagram.getUpdatedBy(),
                diagram.getCreatedAt(), diagram.getUpdatedAt());
    }

    private static String tokenKey(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
