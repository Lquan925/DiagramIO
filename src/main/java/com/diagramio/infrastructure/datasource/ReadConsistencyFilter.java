package com.diagramio.infrastructure.datasource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Filter biên HTTP đảm bảo an toàn ThreadLocal cho {@link DataSourceContextHolder}
 * và hỗ trợ nhất quán đọc-ngay-sau-ghi (read-your-own-writes):
 * <ul>
 *   <li>Luôn xóa {@link DataSourceContextHolder} trong {@code finally} để tránh rò rỉ giữa các request.</li>
 *   <li>Nếu client gửi header {@code X-Read-Preference: primary} hoặc truy cập đường dẫn cần nhất quán mạnh
 *       (mặc định {@code /api/v1/exports} để tránh Replica lag khi poll trạng thái export job vừa tạo),
 *       ép toàn bộ request đọc từ PostgreSQL Primary.</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@EnableConfigurationProperties(DataSourceRoutingProperties.class)
public class ReadConsistencyFilter extends OncePerRequestFilter {

    public static final String READ_PREFERENCE_HEADER = "X-Read-Preference";
    public static final String PRIMARY_PREFERENCE = "primary";

    private final List<String> forcePrimaryPathPrefixes;

    public ReadConsistencyFilter(DataSourceRoutingProperties properties) {
        this.forcePrimaryPathPrefixes = properties.getForcePrimaryPathPrefixes();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean forced = shouldForcePrimary(request);
        if (forced) {
            DataSourceContextHolder.forcePrimary();
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            DataSourceContextHolder.clear();
        }
    }

    private boolean shouldForcePrimary(HttpServletRequest request) {
        String preference = request.getHeader(READ_PREFERENCE_HEADER);
        if (preference != null && PRIMARY_PREFERENCE.equalsIgnoreCase(preference.trim())) {
            return true;
        }
        String uri = request.getRequestURI();
        if (uri == null) {
            return false;
        }
        for (String prefix : forcePrimaryPathPrefixes) {
            if (!prefix.isBlank() && (uri.equals(prefix) || uri.startsWith(prefix + "/"))) {
                return true;
            }
        }
        return false;
    }
}
