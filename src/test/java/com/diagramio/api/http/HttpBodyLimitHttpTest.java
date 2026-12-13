package com.diagramio.api.http;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import com.diagramio.api.GlobalExceptionHandler;
import com.diagramio.config.SecurityConfig;
import com.diagramio.domain.share.ShareService;
import com.diagramio.infrastructure.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.*;

/** Actual Tomcat and production security chain; no database required for transport checks. */
@SpringBootTest(classes = HttpBodyLimitHttpTest.Harness.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.http.max-request-body-size=256B", "rate-limit.auth.store=memory",
                "rate-limit.auth.max-requests=10000", "server.compression.enabled=false"})
class HttpBodyLimitHttpTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class})
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, BodyLimitRequestAdvice.class, Probe.class})
    static class Harness {
        @Bean org.springframework.boot.web.server.WebServerFactoryCustomizer<org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory> nio2Connector() {
            // JBR on this Windows host cannot create the selector's Unix-domain loopback pipe.
            return factory -> factory.setProtocol("org.apache.coyote.http11.Http11Nio2Protocol");
        }
        @Bean org.springframework.boot.web.client.RestTemplateBuilder restTemplateBuilder() {
            return new org.springframework.boot.web.client.RestTemplateBuilder()
                    .requestFactory(org.springframework.http.client.SimpleClientHttpRequestFactory.class);
        }
        @Bean JwtTokenProvider tokens() { return mock(JwtTokenProvider.class); }
        @Bean ShareService shares() { return mock(ShareService.class); }
    }

    @RestController
    static class Probe {
        final AtomicInteger writes = new AtomicInteger();
        @PostMapping("/api/v1/auth/register")
        Map<String, Object> diagramData(@RequestBody com.fasterxml.jackson.databind.JsonNode value) {
            com.diagramio.domain.diagram.DiagramData.of(value.path("data").toString());
            writes.incrementAndGet();
            return Map.of("saved", true);
        }
        @PostMapping("/api/v1/auth/login")
        Map<String, Object> accept(@RequestBody Map<String, Object> value, HttpServletRequest request) {
            writes.incrementAndGet();
            return Map.of("length", request.getContentLengthLong(), "value", value);
        }
    }

    @LocalServerPort int port;
    @Autowired Probe probe;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper mapper;


    @BeforeEach void reset() { probe.writes.set(0); }

    record Response(int statusCode, String body, String contentType) {}

    private Response send(String body, boolean chunked) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var connection = (java.net.HttpURLConnection) URI.create("http://127.0.0.1:" + port
                + "/api/v1/auth/login").toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setDoOutput(true);
        if (chunked) connection.setChunkedStreamingMode(1024);
        else connection.setFixedLengthStreamingMode(bytes.length);
        try {
            try (var output = connection.getOutputStream()) { output.write(bytes); }
            int status = connection.getResponseCode();
            try (var input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                return new Response(status, new String(input.readAllBytes(), StandardCharsets.UTF_8),
                        connection.getContentType());
            }
        } finally {
            connection.disconnect();
        }
    }

    private void rejected(Response response) throws Exception {
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.contentType()).startsWith("application/json");
        var error = mapper.readTree(response.body());
        assertThat(error.path("status").asInt()).isEqualTo(413);
        assertThat(error.path("path").asText()).isEqualTo("/api/v1/auth/login");
        assertThat(probe.writes.get()).isZero();
    }

    @Test void knownLengthAtBoundaryAndOneByteOver() throws Exception {
        assertThat(send("{}" + " ".repeat(254), false).statusCode()).isEqualTo(200);
        probe.writes.set(0);
        rejected(send("{}" + " ".repeat(255), false));
    }

    @Test void actualChunkedRequestHasNoContentLengthAndAcceptsBoundary() throws Exception {
        var response = send("{}" + " ".repeat(254), true);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(response.body()).path("length").asLong()).isEqualTo(-1);
        assertThat(probe.writes.get()).isEqualTo(1);
    }

    @Test void chunkedOverflowInsideJsonIs413Not400() throws Exception {
        rejected(send("{\"value\":\"" + "x".repeat(300) + "\"}", true));
    }

    @Test void chunkedTrailingBodyCannotReachController() throws Exception {
        // Greater than Jackson's usual input buffer: proves unread-tail guard runs before the write.
        rejected(send("{}" + " ".repeat(20000), true));
    }

    @Test void malformedChunkedBodyAboveLimitStillReturns413() throws Exception {
        rejected(send("{bad" + " ".repeat(20000), true));
    }

    @Test void utf8BoundaryCountsBytes() throws Exception {
        String json = "{\"v\":\"" + "ế".repeat(80) + "\"}";
        int bytes = json.getBytes(StandardCharsets.UTF_8).length;
        assertThat(send(json + " ".repeat(256 - bytes), true).statusCode()).isEqualTo(200);
        probe.writes.set(0);
        rejected(send(json + " ".repeat(257 - bytes), true));
    }

    @Test void emptyAndMalformedBodiesRemain400AndSmallRequestWorks() throws Exception {
        assertThat(send("", false).statusCode()).isEqualTo(400);
        assertThat(send("{bad", true).statusCode()).isEqualTo(400);
        assertThat(probe.writes.get()).isZero();
        assertThat(send("{}", false).statusCode()).isEqualTo(200);
    }

    @Test void exactlyOneSecurityFilterAndNoServletFilterBean() {
        assertThat(context.getBeansOfType(HttpBodyLimitFilter.class)).isEmpty();
        long count = context.getBeansOfType(SecurityFilterChain.class).values().stream()
                .flatMap(chain -> chain.getFilters().stream()).filter(HttpBodyLimitFilter.class::isInstance).count();
        assertThat(count).isEqualTo(1);
    }
}
