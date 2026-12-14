package com.diagramio.api.security;

import com.diagramio.api.dto.ErrorResponse;
import com.diagramio.domain.access.Caller;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Filter kiểm soát tần suất theo tầng:
 * <ul>
 *   <li>Auth endpoints gồm /api/v1/auth/login, register, refresh-token: hạn mức chặt theo IP.</li>
 *   <li>Heavy payload endpoints gồm PUT /api/v1/diagrams/{id}, POST versions, POST restore và POST exports: hạn mức riêng tránh nghẽn 2 MB.</li>
 *   <li>API chung dưới /api/v1/**: phân tầng khách anonymous thấp hơn user đã đăng nhập.</li>
 * </ul>
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Set<String> AUTH_ENDPOINTS = Set.of(
            "/api/v1/auth/login",
            "/api/v1/auth/register",
            "/api/v1/auth/refresh-token"
    );

    private static final Pattern DIAGRAM_UPDATE_PATH = Pattern.compile("^/api/v1/diagrams/[^/]+$");
    private static final Pattern DIAGRAM_HEAVY_POST_PATH = Pattern.compile(
            "^/api/v1/diagrams/[^/]+/(?:versions|exports|versions/[^/]+/restore)$");

    private final RateLimiter authRateLimiter;
    private final RateLimiter anonymousLimiter;
    private final RateLimiter authenticatedLimiter;
    private final RateLimiter heavyPayloadLimiter;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(RateLimiter authRateLimiter, ObjectMapper objectMapper) {
        this(authRateLimiter, null, null, null, objectMapper);
    }

    public RateLimitFilter(RateLimiter authRateLimiter,
                           RateLimiter anonymousLimiter,
                           RateLimiter authenticatedLimiter,
                           RateLimiter heavyPayloadLimiter,
                           ObjectMapper objectMapper) {
        this.authRateLimiter = authRateLimiter;
        this.anonymousLimiter = anonymousLimiter;
        this.authenticatedLimiter = authenticatedLimiter;
        this.heavyPayloadLimiter = heavyPayloadLimiter;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String uri = request.getRequestURI();
        if (isAuthEndpoint(request, uri)) {
            if (!checkLimit(authRateLimiter, resolveClientIp(request) + ":" + uri, request, response)) {
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        if (!isThrottledApiPath(uri)) {
            filterChain.doFilter(request, response);
            return;
        }

        String userPrincipal = authenticatedPrincipal();
        String callerKey = userPrincipal != null ? "user:" + userPrincipal : "anon:" + resolveClientIp(request);

        if (isHeavyPayloadEndpoint(request.getMethod(), uri) && heavyPayloadLimiter != null) {
            if (!checkLimit(heavyPayloadLimiter, "heavy:" + callerKey, request, response)) {
                return;
            }
        }

        RateLimiter tierLimiter = userPrincipal != null ? authenticatedLimiter : anonymousLimiter;
        if (tierLimiter != null && !checkLimit(tierLimiter, callerKey, request, response)) {
            return;
        }

        filterChain.doFilter(request, response);
    }

    private boolean checkLimit(RateLimiter limiter,
                               String key,
                               HttpServletRequest request,
                               HttpServletResponse response) throws IOException {
        RateLimitResult result = limiter.tryAcquire(key);
        if (!result.allowed()) {
            handleRateLimitExceeded(request, response, result.retryAfterSeconds());
            return false;
        }
        return true;
    }

    private boolean isAuthEndpoint(HttpServletRequest request, String uri) {
        return "POST".equalsIgnoreCase(request.getMethod()) && AUTH_ENDPOINTS.contains(uri);
    }

    private boolean isThrottledApiPath(String uri) {
        return uri != null && uri.startsWith("/api/v1/") && !uri.equals("/api/v1/health");
    }

    private boolean isHeavyPayloadEndpoint(String method, String uri) {
        if ("PUT".equalsIgnoreCase(method) && DIAGRAM_UPDATE_PATH.matcher(uri).matches()) {
            return true;
        }
        return "POST".equalsIgnoreCase(method) && (DIAGRAM_HEAVY_POST_PATH.matcher(uri).matches()
                || uri.matches("^/api/v1/diagrams/[^/]+/exports$"));
    }

    private String authenticatedPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            return null;
        }
        if (auth.getPrincipal() instanceof Caller caller) {
            return caller.userId() != null ? caller.userId().toString() : null;
        }
        String name = auth.getName();
        return (name == null || name.isBlank()) ? null : name;
    }

    private String resolveClientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int commaIndex = xff.indexOf(',');
            return (commaIndex != -1 ? xff.substring(0, commaIndex) : xff).trim();
        }
        return request.getRemoteAddr();
    }

    private void handleRateLimitExceeded(HttpServletRequest request,
                                         HttpServletResponse response,
                                         long retryAfterSeconds) throws IOException {
        HttpStatus status = HttpStatus.TOO_MANY_REQUESTS;
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));

        ErrorResponse errorResponse = new ErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                "Too many requests. Please try again later.",
                request.getRequestURI()
        );
        objectMapper.writeValue(response.getOutputStream(), errorResponse);
    }
}
