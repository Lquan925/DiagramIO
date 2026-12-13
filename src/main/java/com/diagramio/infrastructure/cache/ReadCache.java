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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class ReadCache {

    private static final int MAX_LOAD_ATTEMPTS = 2;

    private final boolean enabled;
    private final Clock clock;
    private final Duration diagramTtl;
    private final Duration shareTtl;
    private final CacheBackplane backplane;
    private final Cache<UUID, Diagram> diagrams;
    private final Cache<String, DiagramShare> shares;
    private final Object monitor = new Object();
    private final Map<UUID, InFlightLoad<Diagram>> activeDiagrams = new HashMap<>();
    private final Map<String, InFlightLoad<DiagramShare>> activeShares = new HashMap<>();

    public ReadCache(ReadCacheProperties properties, Clock clock, Ticker ticker) {
        this(properties, clock, ticker, NoopCacheBackplane.INSTANCE);
    }

    public ReadCache(ReadCacheProperties properties, Clock clock, Ticker ticker, CacheBackplane backplane) {
        this.enabled = properties.mode() != ReadCacheProperties.Mode.DISABLED;
        this.clock = clock;
        this.diagramTtl = properties.diagramTtl();
        this.shareTtl = properties.shareTtl();
        this.backplane = Objects.requireNonNull(backplane, "backplane");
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
        this.backplane.registerListener(new RemoteInvalidationHandler());
    }

    public Optional<Diagram> findDiagram(UUID id, Supplier<Optional<Diagram>> loader) {
        return load(
                diagrams,
                activeDiagrams,
                id,
                () -> backplane.getDiagram(id).map(ReadCache::copy),
                () -> loader.get().map(ReadCache::copy),
                value -> backplane.putDiagram(id, value, diagramTtl),
                () -> backplane.evictDiagram(id),
                (flight, loaded) -> flight.invalidated
        ).map(ReadCache::copy);
    }

    public Optional<DiagramShare> findShare(String token, Supplier<Optional<DiagramShare>> loader) {
        String key = tokenKey(token);
        Optional<DiagramShare> share = load(
                shares,
                activeShares,
                key,
                () -> backplane.getShare(key, token).filter(value -> !value.isExpired(clock.instant())),
                () -> loader.get().filter(value -> !value.isExpired(clock.instant())),
                value -> {
                    Duration ttl = effectiveShareTtl(value);
                    if (!ttl.isZero() && !ttl.isNegative()) {
                        backplane.putShare(key, value, ttl);
                    }
                },
                () -> backplane.evictShare(key),
                ReadCache::isShareLoadInvalidated);
        if (share.isPresent() && share.get().isExpired(clock.instant())) {
            synchronized (monitor) {
                shares.invalidate(key);
            }
            return Optional.empty();
        }
        return share;
    }

    private Duration effectiveShareTtl(DiagramShare share) {
        if (share.getExpiresAt() == null) {
            return shareTtl;
        }
        Duration remaining = Duration.between(clock.instant(), share.getExpiresAt());
        if (remaining.isZero() || remaining.isNegative()) {
            return Duration.ZERO;
        }
        return remaining.compareTo(shareTtl) < 0 ? remaining : shareTtl;
    }

    private <K, V> Optional<V> load(Cache<K, V> cache,
                                    Map<K, InFlightLoad<V>> activeLoads,
                                    K key,
                                    Supplier<Optional<V>> l2Loader,
                                    Supplier<Optional<V>> dbLoader,
                                    Consumer<V> l2Writer,
                                    Runnable l2Evictor,
                                    BiPredicate<InFlightLoad<V>, Optional<V>> isInvalidated) {
        // Locked snapshot/restore reads must observe the database, not an earlier cached version.
        if (!enabled || TransactionSynchronizationManager.isActualTransactionActive()) {
            return dbLoader.get();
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
                outcome = executeLeaderLoad(cache, activeLoads, key, flight,
                        l2Loader, dbLoader, l2Writer, l2Evictor, isInvalidated);
            } else {
                outcome = awaitFlight(flight);
            }
            if (!outcome.invalidated() || attempt == MAX_LOAD_ATTEMPTS) {
                return outcome.value();
            }
        }
        throw new IllegalStateException("Unreachable");
    }

    private <K, V> LoadOutcome<V> executeLeaderLoad(Cache<K, V> cache,
                                                      Map<K, InFlightLoad<V>> activeLoads,
                                                      K key,
                                                      InFlightLoad<V> flight,
                                                      Supplier<Optional<V>> l2Loader,
                                                      Supplier<Optional<V>> dbLoader,
                                                      Consumer<V> l2Writer,
                                                      Runnable l2Evictor,
                                                      BiPredicate<InFlightLoad<V>, Optional<V>> isInvalidated) {
        try {
            Optional<V> fromL2 = l2Loader.get();
            if (fromL2.isPresent()) {
                LoadOutcome<V> outcome;
                synchronized (monitor) {
                    activeLoads.remove(key, flight);
                    boolean stale = isInvalidated.test(flight, fromL2);
                    if (!stale) {
                        cache.put(key, fromL2.get());
                    }
                    outcome = new LoadOutcome<>(fromL2, stale);
                }
                flight.future.complete(outcome);
                return outcome;
            }

            Optional<V> loaded = dbLoader.get();
            boolean staleBeforeL2;
            synchronized (monitor) {
                staleBeforeL2 = isInvalidated.test(flight, loaded);
                if (staleBeforeL2 || loaded.isEmpty()) {
                    activeLoads.remove(key, flight);
                    LoadOutcome<V> outcome = new LoadOutcome<>(loaded, staleBeforeL2);
                    flight.future.complete(outcome);
                    return outcome;
                }
            }

            // Populate L2 outside monitor, then verify no invalidation arrived mid-write.
            l2Writer.accept(loaded.get());
            LoadOutcome<V> outcome;
            synchronized (monitor) {
                activeLoads.remove(key, flight);
                boolean staleAfterL2 = isInvalidated.test(flight, loaded);
                if (!staleAfterL2) {
                    cache.put(key, loaded.get());
                }
                outcome = new LoadOutcome<>(loaded, staleAfterL2);
            }
            if (outcome.invalidated()) {
                l2Evictor.run();
            }
            flight.future.complete(outcome);
            return outcome;
        } catch (RuntimeException | Error ex) {
            synchronized (monitor) {
                activeLoads.remove(key, flight);
            }
            flight.future.completeExceptionally(ex);
            throw ex;
        }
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
            backplane.onDiagramChanged(id);
            evictLocalDiagram(id);
        });
    }

    public void diagramDeleted(UUID id) {
        afterCommit(() -> {
            backplane.onDiagramDeleted(id);
            evictLocalDiagramDeleted(id);
        });
    }

    public void shareChanged(String token) {
        String key = tokenKey(token);
        afterCommit(() -> {
            backplane.onShareChanged(key);
            evictLocalShareToken(key);
        });
    }

    public void shareChangedById(UUID shareId) {
        afterCommit(() -> {
            backplane.onShareChangedById(shareId);
            evictLocalShareById(shareId);
        });
    }

    public void sharesChanged() {
        afterCommit(() -> {
            backplane.onSharesChanged();
            evictLocalAllShares();
        });
    }

    private void evictLocalDiagram(UUID id) {
        synchronized (monitor) {
            diagrams.invalidate(id);
            invalidateActiveKey(activeDiagrams, id);
        }
    }

    private void evictLocalDiagramDeleted(UUID id) {
        synchronized (monitor) {
            diagrams.invalidate(id);
            invalidateActiveKey(activeDiagrams, id);
            invalidateSharesMatching(share -> id.equals(share.getDiagramId()));
            activeShares.values().forEach(flight -> flight.markDiagramIdInvalidated(id));
        }
    }

    private void evictLocalShareToken(String key) {
        synchronized (monitor) {
            shares.invalidate(key);
            invalidateActiveKey(activeShares, key);
        }
    }

    private void evictLocalShareById(UUID shareId) {
        synchronized (monitor) {
            invalidateSharesMatching(share -> shareId.equals(share.getId()));
            activeShares.values().forEach(flight -> flight.markShareIdInvalidated(shareId));
        }
    }

    private void evictLocalAllShares() {
        synchronized (monitor) {
            shares.invalidateAll();
            invalidateAllActive(activeShares);
        }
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

    private final class RemoteInvalidationHandler implements CacheBackplane.InvalidationListener {
        @Override
        public void onDiagramInvalidated(UUID diagramId) {
            evictLocalDiagram(diagramId);
        }

        @Override
        public void onDiagramDeletedInvalidated(UUID diagramId) {
            evictLocalDiagramDeleted(diagramId);
        }

        @Override
        public void onShareTokenInvalidated(String tokenHash) {
            evictLocalShareToken(tokenHash);
        }

        @Override
        public void onShareIdInvalidated(UUID shareId) {
            evictLocalShareById(shareId);
        }

        @Override
        public void onAllSharesInvalidated() {
            evictLocalAllShares();
        }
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

    public CacheBackplane.BackplaneStats backplaneStats() {
        return backplane.stats();
    }

    public boolean isDistributedHealthy() {
        return backplane.isHealthy();
    }

    private static Diagram copy(Diagram diagram) {
        return new Diagram(diagram.getId(), diagram.getTitle(), diagram.getDiagramType(), diagram.getData(),
                diagram.getVersion(), diagram.isPublic(), diagram.getOwnerId(), diagram.getUpdatedBy(),
                diagram.getCreatedAt(), diagram.getUpdatedAt());
    }

    static String tokenKey(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
