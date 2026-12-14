package com.diagramio.config;

import com.diagramio.domain.DependencyHealthCheck;
import com.diagramio.infrastructure.cache.CacheBackplane;
import com.diagramio.infrastructure.cache.NoopCacheBackplane;
import com.diagramio.infrastructure.cache.ReadCache;
import com.diagramio.infrastructure.cache.ReadCacheProperties;
import com.diagramio.infrastructure.cache.RedisCacheBackplane;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Ticker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

@Configuration
@EnableConfigurationProperties(ReadCacheProperties.class)
public class ReadCacheConfig {

    @Bean
    @ConditionalOnProperty(name = "cache.mode", havingValue = "redis")
    public RedisCacheBackplane redisCacheBackplane(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            ReadCacheProperties properties,
            ObjectProvider<CircuitBreakerRegistry> circuitBreakerRegistryProvider) {
        CircuitBreakerRegistry registry = circuitBreakerRegistryProvider.getIfAvailable();
        CircuitBreaker circuitBreaker = registry == null ? null : registry.circuitBreaker("redisCache");
        return new RedisCacheBackplane(redisTemplate, objectMapper, properties, circuitBreaker);
    }

    @Bean
    @ConditionalOnProperty(name = "cache.mode", havingValue = "redis")
    public DependencyHealthCheck redisHealthCheck(RedisCacheBackplane backplane) {
        return new DependencyHealthCheck() {
            @Override
            public String name() {
                return "redis";
            }

            @Override
            public boolean isUp() {
                return backplane.isHealthy();
            }

            @Override
            public boolean critical() {
                return false;
            }
        };
    }

    @Bean
    @ConditionalOnProperty(name = "cache.mode", havingValue = "redis")
    public RedisMessageListenerContainer readCacheInvalidationListenerContainer(
            RedisConnectionFactory connectionFactory,
            RedisCacheBackplane backplane,
            ReadCacheProperties properties) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        MessageListenerAdapter adapter = new MessageListenerAdapter(backplane, "onMessage");
        adapter.afterPropertiesSet();
        container.addMessageListener(adapter, ChannelTopic.of(properties.redisChannel()));
        return container;
    }

    @Bean
    public ReadCache readCache(ReadCacheProperties properties,
                               Clock clock,
                               ObjectProvider<CacheBackplane> backplaneProvider) {
        CacheBackplane backplane = backplaneProvider.getIfAvailable(() -> NoopCacheBackplane.INSTANCE);
        return new ReadCache(properties, clock, Ticker.systemTicker(), backplane);
    }
}
