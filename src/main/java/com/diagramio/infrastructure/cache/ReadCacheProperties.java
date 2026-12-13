package com.diagramio.infrastructure.cache;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "cache")
public record ReadCacheProperties(Mode mode, long diagramMaxWeightBytes, Duration diagramTtl,
                                  long shareMaxEntries, Duration shareTtl,
                                  String redisChannel, String redisKeyPrefix) {

    public static final String DEFAULT_REDIS_CHANNEL = "diagramio:cache:invalidation:v1";
    public static final String DEFAULT_REDIS_KEY_PREFIX = "diagramio:cache:";

    public enum Mode { DISABLED, LOCAL, REDIS }

    public ReadCacheProperties(Mode mode, long diagramMaxWeightBytes, Duration diagramTtl,
                               long shareMaxEntries, Duration shareTtl) {
        this(mode, diagramMaxWeightBytes, diagramTtl, shareMaxEntries, shareTtl,
                DEFAULT_REDIS_CHANNEL, DEFAULT_REDIS_KEY_PREFIX);
    }

    @ConstructorBinding
    public ReadCacheProperties {
        Objects.requireNonNull(mode, "cache.mode is required");
        if (diagramMaxWeightBytes <= 0 || shareMaxEntries <= 0) {
            throw new IllegalArgumentException("Cache capacity must be positive");
        }
        requirePositiveTtl(diagramTtl);
        requirePositiveTtl(shareTtl);
        redisChannel = (redisChannel == null || redisChannel.isBlank()) ? DEFAULT_REDIS_CHANNEL : redisChannel.trim();
        redisKeyPrefix = (redisKeyPrefix == null || redisKeyPrefix.isBlank())
                ? DEFAULT_REDIS_KEY_PREFIX : redisKeyPrefix.trim();
    }

    private static void requirePositiveTtl(Duration ttl) {
        Objects.requireNonNull(ttl, "Cache TTL is required");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("Cache TTL must be positive");
        }
        ttl.toNanos();
    }
}
