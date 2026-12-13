package com.diagramio.domain.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.exception.InvalidInputException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ExportContractTest {

    private final Instant now = Instant.parse("2026-12-13T00:00:00Z");

    private ExportJob pending() {
        return ExportJob.pending(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                ExportFormat.JSON, UUID.randomUUID(), now);
    }

    private ExportArtifact artifact() {
        return new ExportArtifact("exports/job/result.json", "application/json", 2);
    }

    @Test
    void lifecycleRetainsOriginalAndPublishesArtifactOnlyOnCompletion() {
        ExportJob initial = pending();
        ExportJob active = initial.start(now.plusSeconds(1));
        ExportJob complete = active.complete(artifact(), now.plusSeconds(2));
        assertThat(initial.status()).isEqualTo(ExportJobStatus.PENDING);
        assertThat(initial.startedAt()).isNull();
        assertThat(active.status()).isEqualTo(ExportJobStatus.PROCESSING);
        assertThat(complete.status()).isEqualTo(ExportJobStatus.COMPLETED);
        assertThat(complete.artifact()).isEqualTo(artifact());
        assertThat(complete.snapshotRef()).isEqualTo(initial.snapshotRef());
        assertThat(complete.failure()).isNull();
    }

    @Test
    void completionCannotSkipProcessing() {
        assertThatThrownBy(() -> pending().complete(artifact(), now)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void terminalStatesCannotBeOverwritten() {
        ExportJob completed = pending().start(now).complete(artifact(), now);
        ExportJob failed = pending().start(now).fail(ExportFailure.RENDER_FAILED, now);
        for (ExportJob terminal : new ExportJob[]{completed, failed}) {
            assertThatThrownBy(() -> terminal.start(now)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> terminal.complete(artifact(), now)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> terminal.fail(ExportFailure.INTERNAL_FAILURE, now))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(failed.artifact()).isNull();
        assertThat(failed.failure()).isEqualTo(ExportFailure.RENDER_FAILED);
    }

    @Test
    void rejectsMissingResultsAndBackwardsTime() {
        ExportJob active = pending().start(now.plusSeconds(1));
        assertThatThrownBy(() -> active.complete(null, now.plusSeconds(2))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> active.fail(null, now.plusSeconds(2))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> pending().start(now.minusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> active.complete(artifact(), now)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reconstructionCannotBypassStateInvariants() {
        ExportJob j = pending();
        assertThatThrownBy(() -> new ExportJob(j.jobId(), j.diagramId(), j.requestedBy(), j.format(),
                j.snapshotRef(), ExportJobStatus.COMPLETED, now, now, now, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void snapshotAndRenderedBytesAreImmutable() {
        StringBuilder source = new StringBuilder("{\"nodes\":[],\"edges\":[]}");
        ExportSnapshot snapshot = new ExportSnapshot(UUID.randomUUID(), UUID.randomUUID(), 0,
                "Original", DiagramData.of(source.toString()), now);
        source.replace(0, source.length(), "changed");
        assertThat(snapshot.data().json()).isEqualTo("{\"nodes\":[],\"edges\":[]}");
        byte[] bytes = {1, 2};
        ExportContent content = new ExportContent(bytes, "application/json");
        bytes[0] = 9;
        content.bytes()[1] = 9;
        assertThat(content.bytes()).containsExactly((byte) 1, (byte) 2);
    }

    @Test
    void artifactRejectsUrlsAndInvalidSize() {
        assertThatThrownBy(() -> new ExportArtifact("https://store/file?signature=secret", "application/json", 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExportArtifact("key", "application/json", -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fakePortsExerciseProposedFlowWithoutProductionWiring() {
        ExportRenderer renderer = (snapshot, format) -> new ExportContent(
                snapshot.data().json().getBytes(StandardCharsets.UTF_8), "application/json");
        Map<UUID, ExportContent> objects = new HashMap<>();
        ExportStorage storage = (id, content) -> {
            objects.putIfAbsent(id, content);
            return new ExportArtifact("exports/" + id + "/result.json", content.contentType(), content.bytes().length);
        };
        ExportJob j = pending();
        ExportSnapshot s = new ExportSnapshot(j.snapshotRef(), j.diagramId(), 0, "Test", DiagramData.EMPTY, now);
        ExportContent content = renderer.render(s, j.format());
        ExportArtifact result = storage.store(j.jobId(), content);
        assertThat(storage.store(j.jobId(), content)).isEqualTo(result);
        assertThat(objects).hasSize(1);
        assertThat(j.start(now).complete(result, now).artifact()).isEqualTo(result);
    }

    @Test
    void failingFakeDoesNotCompleteJob() {
        ExportRenderer broken = (snapshot, format) -> {
            throw new IllegalStateException("synthetic failure");
        };
        ExportJob active = pending().start(now);
        ExportSnapshot s = new ExportSnapshot(active.snapshotRef(), active.diagramId(), 0, "Test", DiagramData.EMPTY, now);
        assertThatThrownBy(() -> broken.render(s, active.format())).isInstanceOf(IllegalStateException.class);
        assertThat(active.status()).isEqualTo(ExportJobStatus.PROCESSING);
        assertThat(active.fail(ExportFailure.RENDER_FAILED, now).status()).isEqualTo(ExportJobStatus.FAILED);
    }

    @Test
    void formatParsingDefaultsToJsonAndRejectsUnknown() {
        assertThat(ExportFormat.from(null)).isEqualTo(ExportFormat.JSON);
        assertThat(ExportFormat.from(" ")).isEqualTo(ExportFormat.JSON);
        assertThat(ExportFormat.from("svg")).isEqualTo(ExportFormat.SVG);
        assertThat(ExportFormat.from("PNG")).isEqualTo(ExportFormat.PNG);
        assertThatThrownBy(() -> ExportFormat.from("pdf")).isInstanceOf(InvalidInputException.class);
    }
}
