package com.diagramio.api.http;

import static org.assertj.core.api.Assertions.assertThat;
import java.net.URI;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Transport + real DiagramData validation, with production 8 MiB default and no database. */
@SpringBootTest(classes = HttpBodyLimitHttpTest.Harness.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.http.max-request-body-size=8MB", "rate-limit.auth.store=memory",
                "rate-limit.auth.max-requests=10000", "server.compression.enabled=false"})
class HttpBodyDataLimitHttpTest {
    @LocalServerPort int port;
    @Autowired HttpBodyLimitHttpTest.Probe probe;

    @Test void diagramDataAbove2MiBAndBelow8MiBStillReturns400BeforeWrite() throws Exception {
        probe.writes.set(0);
        String json = "{\"data\":{\"nodes\":[{\"label\":\"" + "x".repeat(2 * 1024 * 1024)
                + "\"}],\"edges\":[]}}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        assertThat(body.length).isBetween(2 * 1024 * 1024 + 1, 8 * 1024 * 1024 - 1);
        var connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port
                + "/api/v1/auth/register").toURL().openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        try {
            try (var output = connection.getOutputStream()) { output.write(body); }
            assertThat(connection.getResponseCode()).isEqualTo(400);
            try (var input = connection.getErrorStream()) {
                assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8)).contains("data must not exceed 2 MB");
            }
            assertThat(probe.writes.get()).isZero();
        } finally { connection.disconnect(); }
    }
}
