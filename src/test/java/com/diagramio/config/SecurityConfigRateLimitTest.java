package com.diagramio.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.diagramio.api.security.InMemoryRateLimiter;
import com.diagramio.api.security.RateLimitResult;
import com.diagramio.api.security.RateLimiter;
import com.diagramio.domain.security.RateLimitDecision;
import com.diagramio.domain.security.RateLimitStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

class SecurityConfigRateLimitTest {

    private final SecurityConfig config = new SecurityConfig();

    @Test
    void usesSharedRateLimitStoreWhenModeIsPostgresAndStoreBeanExists() {
        RateLimitStore store = mock(RateLimitStore.class);
        when(store.tryAcquire("k1")).thenReturn(RateLimitDecision.allow());
        when(store.tryAcquire("k2")).thenReturn(RateLimitDecision.deny(22));

        RateLimiter limiter = config.rateLimiter(
                providerOf(store), providerOf(mock(JdbcTemplate.class)), "postgres", 10, 60, 10_000L);

        assertThat(limiter.tryAcquire("k1")).isEqualTo(RateLimitResult.allow());
        assertThat(limiter.tryAcquire("k2")).isEqualTo(RateLimitResult.deny(22));
        verify(store).tryAcquire("k1");
        verify(store).tryAcquire("k2");
    }

    @Test
    void usesInMemoryLimiterWhenModeIsMemoryEvenIfSharedStoreExists() {
        RateLimitStore store = mock(RateLimitStore.class);

        RateLimiter limiter = config.rateLimiter(
                providerOf(store), providerOf(mock(JdbcTemplate.class)), "memory", 1, 60, 2L);

        assertThat(limiter).isInstanceOf(InMemoryRateLimiter.class);
        assertThat(limiter.tryAcquire("k1").allowed()).isTrue();
        assertThat(limiter.tryAcquire("k1").allowed()).isFalse();
        assertThat(limiter.tryAcquire("k2").allowed()).isTrue();
        assertThat(limiter.tryAcquire("k3").allowed()).isTrue();
        InMemoryRateLimiter inMemory = (InMemoryRateLimiter) limiter;
        inMemory.cleanUp();
        assertThat(inMemory.estimatedSize()).isLessThanOrEqualTo(2L);
        verifyNoInteractions(store);
    }

    @Test
    void failsFastWhenPostgresModeHasJdbcTemplateWithoutRateLimitStore() {
        assertThatThrownBy(() -> config.rateLimiter(
                providerOf(null), providerOf(mock(JdbcTemplate.class)), "postgres", 10, 60, 10_000L))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void fallsBackToInMemoryWhenBothStoreAndJdbcTemplateAreAbsent() {
        RateLimiter limiter = config.rateLimiter(
                providerOf(null), providerOf(null), "postgres", 10, 60, 10_000L);

        assertThat(limiter).isInstanceOf(InMemoryRateLimiter.class);
    }

    @Test
    void rejectsUnsupportedStoreMode() {
        assertThatThrownBy(() -> config.rateLimiter(
                providerOf(null), providerOf(null), "redis", 10, 60, 10_000L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T instance) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(instance);
        return provider;
    }
}
