package com.diagramio.api.security;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.api.auth.AuthController;
import com.diagramio.config.SecurityConfig;
import com.diagramio.domain.auth.AuthService;
import com.diagramio.domain.auth.AuthTokens;
import com.diagramio.domain.share.ShareService;
import com.diagramio.infrastructure.security.JwtTokenProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(
        controllers = AuthController.class,
        properties = {
                "rate-limit.auth.max-requests=2",
                "rate-limit.auth.window-seconds=60"
        }
)
@Import(SecurityConfig.class)
class RateLimitSecurityIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private ShareService shareService;

    @Test
    void loginRequestsExceedingQuota_return429ThroughSecurityFilterChain() throws Exception {
        when(authService.login("uet@gmail.com", "uet123456")).thenReturn(new AuthTokens("access", "refresh"));
        String body = "{\"email\":\"uet@gmail.com\",\"password\":\"uet123456\"}";

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/v1/auth/login")
                            .header("X-Forwarded-For", "198.51.100.42")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", "198.51.100.42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.error").value("Too Many Requests"))
                .andExpect(jsonPath("$.message").value("Too many requests. Please try again later."))
                .andExpect(jsonPath("$.path").value("/api/v1/auth/login"));

        // Request thứ 3 bị chặn ngay ở RateLimitFilter, không chạm tới AuthService
        verify(authService, times(2)).login("uet@gmail.com", "uet123456");
    }
}
