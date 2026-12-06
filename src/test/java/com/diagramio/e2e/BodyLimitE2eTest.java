package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "app.http.max-request-body-size=512B")
class BodyLimitE2eTest extends E2eTestBase {
    @Test
    void rejectedKnownLengthAndChunkedUpdateLeaveDiagramAndSnapshotsUnchanged() throws Exception {
        Actor owner = registerAndLogin();
        String id = createDiagramId(owner);
        createVersion(owner, id, "target");
        var before = getDiagram(owner, id);
        var history = allPages(owner, API + "/diagrams/" + id + "/versions");
        var body = obj("title", before.path("title").asText(), "diagramType", "UML",
                "version", before.path("version").asInt(), "data", emptyData(), "isPublic", false);
        String oversized = body.toString() + " ".repeat(513);
        assertError(put(API + "/diagrams/" + id).as(owner).rawJson(oversized).send(), 413);
        byte[] bytes = oversized.getBytes(StandardCharsets.UTF_8);
        var response = java.net.http.HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + API + "/diagrams/" + id))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + owner.accessToken())
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(getDiagram(owner, id)).isEqualTo(before);
        assertThat(allPages(owner, API + "/diagrams/" + id + "/versions")).isEqualTo(history);
    }
}
