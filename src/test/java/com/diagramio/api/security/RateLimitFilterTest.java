package com.diagramio.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitFilterTest {

    private RateLimiter rateLimiter;
    private ObjectMapper objectMapper;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        rateLimiter = mock(RateLimiter.class);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        filter = new RateLimitFilter(rateLimiter, objectMapper);
    }

    @Test
    void allowsRequestsUnderLimit() throws ServletException, IOException {
        when(rateLimiter.tryAcquire(anyString())).thenReturn(RateLimitResult.allow());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("192.168.1.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
        verify(rateLimiter).tryAcquire("192.168.1.1:/api/v1/auth/login");
    }

    @Test
    void blocksRequestsExceedingLimitWith429AndUnifiedErrorResponse() throws ServletException, IOException {
        when(rateLimiter.tryAcquire("192.168.1.1:/api/v1/auth/login"))
                .thenReturn(RateLimitResult.deny(45));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setRemoteAddr("192.168.1.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("45");
        assertThat(response.getContentType()).contains("application/json");
        assertThat(chain.getRequest()).isNull(); // Request bị chặn lại, không đi tiếp vào controller

        JsonNode json = objectMapper.readTree(response.getContentAsString());
        assertThat(json.path("status").asInt()).isEqualTo(429);
        assertThat(json.path("error").asText()).isEqualTo("Too Many Requests");
        assertThat(json.path("message").asText()).isEqualTo("Too many requests. Please try again later.");
        assertThat(json.path("path").asText()).isEqualTo("/api/v1/auth/login");
        assertThat(json.path("timestamp").asText()).isNotBlank();
    }

    @Test
    void ignoresNonProtectedEndpoints() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/health");
        request.setRemoteAddr("192.168.1.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
        verify(rateLimiter, never()).tryAcquire(anyString());
    }

    @Test
    void ignoresNonPostRequestsOnAuthEndpoints() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/login");
        request.setRemoteAddr("192.168.1.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        verify(rateLimiter, never()).tryAcquire(anyString());
    }

    @Test
    void extractsClientIpFromXForwardedFor() throws ServletException, IOException {
        when(rateLimiter.tryAcquire(anyString())).thenReturn(RateLimitResult.allow());

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/register");
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Forwarded-For", "203.0.113.195, 70.41.3.18, 150.172.238.178");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        verify(rateLimiter).tryAcquire("203.0.113.195:/api/v1/auth/register");
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void tieredThrottlingGivesAuthenticatedUsersHigherQuotaThanAnonymous() throws ServletException, IOException {
        RateLimitFilter tiered = new RateLimitFilter(
                rateLimiter,
                new InMemoryRateLimiter(1, Duration.ofSeconds(60)),
                new InMemoryRateLimiter(3, Duration.ofSeconds(60)),
                new InMemoryRateLimiter(1, Duration.ofSeconds(60)),
                objectMapper
        );

        // Anonymous: 1st allowed, 2nd -> 429
        MockHttpServletResponse anon1 = invoke(tiered, "GET", "/api/v1/diagrams/public", "10.0.0.5");
        MockHttpServletResponse anon2 = invoke(tiered, "GET", "/api/v1/diagrams/public", "10.0.0.5");
        assertThat(anon1.getStatus()).isEqualTo(200);
        assertThat(anon2.getStatus()).isEqualTo(429);

        // Authenticated user: 3 allowed, 4th -> 429
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user-123", null, List.of()));
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.5").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.5").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.5").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.5").getStatus()).isEqualTo(429);
    }

    @Test
    void heavyPayloadEndpointsUseDedicatedQuota() throws ServletException, IOException {
        RateLimitFilter tiered = new RateLimitFilter(
                rateLimiter,
                new InMemoryRateLimiter(10, Duration.ofSeconds(60)),
                new InMemoryRateLimiter(10, Duration.ofSeconds(60)),
                new InMemoryRateLimiter(1, Duration.ofSeconds(60)),
                objectMapper
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user-999", null, List.of()));

        assertThat(invoke(tiered, "PUT", "/api/v1/diagrams/d1", "10.0.0.9").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "POST", "/api/v1/diagrams/d1/exports", "10.0.0.9").getStatus()).isEqualTo(429);
        assertThat(invoke(tiered, "POST", "/api/v1/diagrams/d1/versions/v1/restore", "10.0.0.9").getStatus()).isEqualTo(429);
        // Normal reads are still allowed under authenticated quota
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams/d1", "10.0.0.9").getStatus()).isEqualTo(200);
    }

    @Test
    void callerWithoutUserIdUsesAnonymousTierWhileJwtCallerUsesUserIdKey() throws ServletException, IOException {
        RateLimitFilter tiered = new RateLimitFilter(
                rateLimiter,
                new InMemoryRateLimiter(1, Duration.ofSeconds(60)),
                new InMemoryRateLimiter(2, Duration.ofSeconds(60)),
                new InMemoryRateLimiter(1, Duration.ofSeconds(60)),
                objectMapper
        );

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(Caller.shareToken(UUID.randomUUID(), ShareRole.VIEW), null, List.of()));
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams/public", "10.0.0.15").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams/public", "10.0.0.15").getStatus()).isEqualTo(429);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(Caller.user(UUID.randomUUID()), null, List.of()));
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.15").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.15").getStatus()).isEqualTo(200);
        assertThat(invoke(tiered, "GET", "/api/v1/diagrams", "10.0.0.15").getStatus()).isEqualTo(429);
    }

    private MockHttpServletResponse invoke(RateLimitFilter target, String method, String uri, String ip)
            throws ServletException, IOException {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr(ip);
        MockHttpServletResponse res = new MockHttpServletResponse();
        target.doFilter(req, res, new MockFilterChain());
        return res;
    }
}
