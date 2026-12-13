package com.diagramio.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.share.DiagramShare;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class RedisCacheBackplaneTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ReadCacheProperties properties = new ReadCacheProperties(
            ReadCacheProperties.Mode.REDIS,
            4 * 1024 * 1024,
            Duration.ofSeconds(60),
            1000,
            Duration.ofSeconds(30),
            "diagramio:test:invalidation",
            "test:");

    private FakeRedisCluster fakeRedis;
    private RedisCacheBackplane backplaneA;
    private RedisCacheBackplane backplaneB;
    private ReadCache cacheA;
    private ReadCache cacheB;

    @BeforeEach
    void setUp() {
        fakeRedis = new FakeRedisCluster();
        backplaneA = new RedisCacheBackplane(fakeRedis.templateFor("instance-a"), objectMapper, properties, "instance-a");
        backplaneB = new RedisCacheBackplane(fakeRedis.templateFor("instance-b"), objectMapper, properties, "instance-b");
        fakeRedis.subscribe(backplaneA, backplaneB);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        cacheA = new ReadCache(properties, clock, Ticker.systemTicker(), backplaneA);
        cacheB = new ReadCache(properties, clock, Ticker.systemTicker(), backplaneB);
    }

    @Test
    void warmsL2RedisAcrossInstancesWithoutSecondDbQueryAndInvalidatesViaPubSub() {
        UUID diagramId = UUID.randomUUID();
        Diagram v1 = diagram(diagramId, 1, "v1");
        Diagram v2 = diagram(diagramId, 2, "v2");
        AtomicReference<Diagram> db = new AtomicReference<>(v1);
        AtomicInteger dbLoads = new AtomicInteger();

        // Instance A warms L1 + L2 from DB.
        assertThat(cacheA.findDiagram(diagramId, () -> {
            dbLoads.incrementAndGet();
            return Optional.of(db.get());
        })).get().extracting(Diagram::getVersion).isEqualTo(1);
        assertThat(dbLoads.get()).isEqualTo(1);

        // Instance B cold L1 hits L2 Redis -> 0 extra DB loads.
        assertThat(cacheB.findDiagram(diagramId, () -> {
            dbLoads.incrementAndGet();
            return Optional.of(db.get());
        })).get().extracting(Diagram::getVersion).isEqualTo(1);
        assertThat(dbLoads.get()).isEqualTo(1);
        assertThat(cacheB.backplaneStats().l2Hits()).isEqualTo(1);

        // Instance A updates DB and invalidates -> Pub/Sub evicts B's L1 and deletes L2.
        db.set(v2);
        cacheA.diagramChanged(diagramId);

        assertThat(cacheB.findDiagram(diagramId, () -> {
            dbLoads.incrementAndGet();
            return Optional.of(db.get());
        })).get().extracting(Diagram::getVersion).isEqualTo(2);
        assertThat(dbLoads.get()).isEqualTo(2);
        assertThat(backplaneB.stats().invalidationsReceived()).isEqualTo(1);
        assertThat(backplaneA.stats().invalidationsReceived()).isZero(); // self-origin ignored
    }

    @Test
    void shareStoredWithoutRawTokenAndScopedInvalidationsPreserveOtherShares() {
        UUID diagram1 = UUID.randomUUID();
        UUID diagram2 = UUID.randomUUID();
        UUID share1Id = UUID.randomUUID();
        UUID share2Id = UUID.randomUUID();
        String rawToken1 = "secret-token-one-12345";
        String rawToken2 = "secret-token-two-67890";

        DiagramShare s1 = new DiagramShare(share1Id, diagram1, rawToken1, ShareRole.EDIT, NOW, NOW.plusSeconds(10));
        DiagramShare s2 = new DiagramShare(share2Id, diagram2, rawToken2, ShareRole.VIEW, NOW, NOW.plusSeconds(300));

        // Instance A caches both shares.
        cacheA.findShare(rawToken1, () -> Optional.of(s1));
        cacheA.findShare(rawToken2, () -> Optional.of(s2));

        // Raw token must never appear in Redis storage, and TTL for s1 is capped at 10s (< 30s).
        String hash1 = ReadCache.tokenKey(rawToken1);
        assertThat(fakeRedis.values.get("test:share:" + hash1)).doesNotContain(rawToken1);
        assertThat(fakeRedis.ttls.get("test:share:" + hash1)).isEqualTo(Duration.ofSeconds(10));

        // Instance B loads both from L2 into its L1.
        AtomicInteger dbCalls = new AtomicInteger();
        assertThat(cacheB.findShare(rawToken1, () -> {
            dbCalls.incrementAndGet();
            return Optional.of(s1);
        })).get().extracting(DiagramShare::getShareToken).isEqualTo(rawToken1);
        assertThat(cacheB.findShare(rawToken2, () -> {
            dbCalls.incrementAndGet();
            return Optional.of(s2);
        })).get().extracting(DiagramShare::getRole).isEqualTo(ShareRole.VIEW);
        assertThat(dbCalls.get()).isZero();

        // Revoke/change share1 by ID on A -> B evicts s1 only, keeping s2 warm.
        cacheA.shareChangedById(share1Id);

        assertThat(cacheB.findShare(rawToken1, () -> {
            dbCalls.incrementAndGet();
            return Optional.empty();
        })).isEmpty();
        assertThat(dbCalls.get()).isEqualTo(1);

        assertThat(cacheB.findShare(rawToken2, () -> {
            dbCalls.incrementAndGet();
            return Optional.of(s2);
        })).isPresent();
        assertThat(dbCalls.get()).isEqualTo(1); // s2 stayed warm!

        // Delete diagram2 on A -> B evicts s2.
        cacheA.diagramDeleted(diagram2);
        assertThat(cacheB.findShare(rawToken2, () -> {
            dbCalls.incrementAndGet();
            return Optional.empty();
        })).isEmpty();
        assertThat(dbCalls.get()).isEqualTo(2);
    }

    @Test
    void failsOpenToDatabaseWhenRedisThrowsExceptions() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> failingValues = mock(ValueOperations.class);
        when(failingValues.get(anyString())).thenThrow(new RuntimeException("Redis down"));
        StringRedisTemplate brokenTemplate = mock(StringRedisTemplate.class);
        when(brokenTemplate.opsForValue()).thenReturn(failingValues);
        when(brokenTemplate.convertAndSend(anyString(), anyString())).thenThrow(new RuntimeException("Redis down"));
        when(brokenTemplate.execute(any(org.springframework.data.redis.core.RedisCallback.class)))
                .thenThrow(new RuntimeException("Redis down"));

        RedisCacheBackplane broken = new RedisCacheBackplane(brokenTemplate, objectMapper, properties, "broken");
        ReadCache resilientCache = new ReadCache(properties, Clock.fixed(NOW, ZoneOffset.UTC),
                Ticker.systemTicker(), broken);

        UUID id = UUID.randomUUID();
        Diagram d = diagram(id, 1, "Fallback");
        assertThat(resilientCache.findDiagram(id, () -> Optional.of(d)))
                .get()
                .extracting(Diagram::getId, Diagram::getTitle)
                .containsExactly(id, "Fallback");
        resilientCache.diagramChanged(id);
        assertThat(resilientCache.backplaneStats().fallbacks()).isGreaterThanOrEqualTo(2);
        assertThat(resilientCache.isDistributedHealthy()).isFalse();
    }

    private static Diagram diagram(UUID id, int version, String title) {
        return new Diagram(id, title, DiagramType.UML, DiagramData.EMPTY, version,
                false, UUID.randomUUID(), null, NOW, NOW);
    }

    /** Fake in-memory Redis cluster supporting String values, Sets, TTLs, and synchronous Pub/Sub dispatch. */
    private static final class FakeRedisCluster {
        final Map<String, String> values = new HashMap<>();
        final Map<String, Set<String>> sets = new HashMap<>();
        final Map<String, Duration> ttls = new HashMap<>();
        final CopyOnWriteArrayList<RedisCacheBackplane> subscribers = new CopyOnWriteArrayList<>();

        void subscribe(RedisCacheBackplane... listeners) {
            for (RedisCacheBackplane l : listeners) {
                subscribers.add(l);
            }
        }

        @SuppressWarnings("unchecked")
        StringRedisTemplate templateFor(String label) {
            ValueOperations<String, String> valueOps = mock(ValueOperations.class);
            when(valueOps.get(anyString())).thenAnswer(inv -> values.get(inv.getArgument(0)));
            org.mockito.Mockito.doAnswer(inv -> {
                String k = inv.getArgument(0);
                String v = inv.getArgument(1);
                Duration ttl = inv.getArgument(2);
                values.put(k, v);
                ttls.put(k, ttl);
                return null;
            }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

            SetOperations<String, String> setOps = mock(SetOperations.class);
            when(setOps.add(anyString(), any(String[].class))).thenAnswer(inv -> {
                String k = inv.getArgument(0);
                Set<String> set = sets.computeIfAbsent(k, ignored -> new HashSet<>());
                long added = 0;
                for (int i = 1; i < inv.getArguments().length; i++) {
                    Object arg = inv.getArgument(i);
                    if (arg instanceof String s) {
                        if (set.add(s)) {
                            added++;
                        }
                    } else if (arg instanceof String[] arr) {
                        for (String s : arr) {
                            if (set.add(s)) {
                                added++;
                            }
                        }
                    }
                }
                return added;
            });
            when(setOps.members(anyString())).thenAnswer(inv -> sets.getOrDefault(inv.getArgument(0), Set.of()));

            StringRedisTemplate template = mock(StringRedisTemplate.class);
            when(template.opsForValue()).thenReturn(valueOps);
            when(template.opsForSet()).thenReturn(setOps);
            when(template.expire(anyString(), any(Duration.class))).thenAnswer(inv -> {
                ttls.put(inv.getArgument(0), inv.getArgument(1));
                return true;
            });
            when(template.delete(anyString())).thenAnswer(inv -> {
                String k = inv.getArgument(0);
                boolean removed = values.remove(k) != null || sets.remove(k) != null;
                ttls.remove(k);
                return removed;
            });
            when(template.delete(any(Collection.class))).thenAnswer(inv -> {
                Collection<String> keys = inv.getArgument(0);
                long count = 0;
                for (String k : keys) {
                    if (values.remove(k) != null || sets.remove(k) != null) {
                        count++;
                    }
                    ttls.remove(k);
                }
                return count;
            });
            org.mockito.Mockito.doAnswer(inv -> {
                String payload = inv.getArgument(1);
                for (RedisCacheBackplane sub : subscribers) {
                    sub.onMessage(payload);
                }
                return null;
            }).when(template).convertAndSend(anyString(), anyString());
            return template;
        }
    }
}
