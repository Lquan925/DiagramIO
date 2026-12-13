package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.exception.ExportRenderException;
import com.diagramio.domain.export.ExportContent;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportSnapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class DiagramExportRendererAdapterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final DiagramExportRendererAdapter renderer = new DiagramExportRendererAdapter(objectMapper);

    private ExportSnapshot sampleSnapshot(String title, String json) {
        return new ExportSnapshot(
                UUID.randomUUID(),
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                4,
                title,
                DiagramData.of(json),
                Instant.parse("2026-12-13T10:15:30Z"));
    }

    @Test
    void rendersJsonKeepingDiagramMetadataAndStructuredData() throws Exception {
        ExportSnapshot snapshot = sampleSnapshot("Orders ERD",
                "{\"nodes\":[{\"id\":\"u1\",\"label\":\"Users\"}],\"edges\":[{\"from\":\"u1\",\"to\":\"u1\"}]}");

        ExportContent content = renderer.render(snapshot, ExportFormat.JSON);

        assertThat(content.contentType()).isEqualTo("application/json");
        JsonNode root = objectMapper.readTree(content.bytes());
        assertThat(root.path("diagramId").asText()).isEqualTo("11111111-1111-1111-1111-111111111111");
        assertThat(root.path("title").asText()).isEqualTo("Orders ERD");
        assertThat(root.path("version").asInt()).isEqualTo(4);
        assertThat(root.path("data").path("nodes")).hasSize(1);
        assertThat(root.path("data").path("nodes").get(0).path("label").asText()).isEqualTo("Users");
    }

    @Test
    void rendersSvgAndEscapesXmlSpecialCharactersToPreventXss() {
        ExportSnapshot snapshot = sampleSnapshot("<script>alert(1)</script> & Flow",
                "{\"nodes\":[{\"id\":\"n1\",\"label\":\"A & B <tag>\",\"x\":50,\"y\":40},"
                        + "{\"id\":\"n2\",\"label\":\"User's Node\",\"x\":320,\"y\":120}],"
                        + "\"edges\":[{\"source\":\"n1\",\"target\":\"n2\"}]}");

        ExportContent content = renderer.render(snapshot, ExportFormat.SVG);
        String svg = new String(content.bytes(), StandardCharsets.UTF_8);

        assertThat(content.contentType()).isEqualTo("image/svg+xml");
        assertThat(svg).contains("<svg xmlns=\"http://www.w3.org/2000/svg\"")
                .contains("<rect")
                .contains("<line")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; Flow")
                .contains("A &amp; B &lt;tag&gt;")
                .contains("User&#39;s Node")
                .doesNotContain("<script>");
    }

    @Test
    void rendersDecodableDeterministicPngWithoutAwtDependencies() throws Exception {
        ExportSnapshot snapshot = sampleSnapshot("Auth Sequence",
                "{\"nodes\":[{\"id\":\"c\",\"label\":\"Client\"},{\"id\":\"s\",\"label\":\"Server\"}],"
                        + "\"edges\":[{\"source\":\"c\",\"target\":\"s\"}]}");

        ExportContent first = renderer.render(snapshot, ExportFormat.PNG);
        ExportContent second = renderer.render(snapshot, ExportFormat.PNG);

        assertThat(first.contentType()).isEqualTo("image/png");
        assertThat(first.bytes()).isEqualTo(second.bytes());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(first.bytes()));
        assertThat(image).isNotNull();
        assertThat(image.getWidth()).isGreaterThanOrEqualTo(480);
        assertThat(image.getHeight()).isGreaterThanOrEqualTo(240);
    }

    @Test
    void translatesMalformedStoredJsonIntoExportRenderException() {
        ExportSnapshot broken = new ExportSnapshot(
                UUID.randomUUID(),
                UUID.randomUUID(),
                1,
                "Broken",
                DiagramData.fromStorage("{not-json"),
                Instant.now());

        assertThatThrownBy(() -> renderer.render(broken, ExportFormat.SVG))
                .isInstanceOf(ExportRenderException.class);
    }
}
