package com.diagramio.domain.export;

import static org.assertj.core.api.Assertions.*;

import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.exception.InvalidInputException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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

    private ExportJob active() {
        return pending().claim(UUID.randomUUID(), now, Duration.ofSeconds(10), 3);
    }

    private ExportArtifact artifact() {
        return new ExportArtifact("exports/job/1/result.json", "application/json", 2);
    }

    @Test
    void lifecycleRetainsOriginalAndPublishesArtifactOnlyOnCompletion() {
        ExportJob initial = pending();
        ExportJob active = initial.claim(UUID.randomUUID(), now.plusSeconds(1), Duration.ofSeconds(10), 3);
        ExportJob complete = active.complete(active.activeLease(), artifact(), now.plusSeconds(2));
        assertThat(initial.status()).isEqualTo(ExportJobStatus.PENDING);
        assertThat(initial.startedAt()).isNull();
        assertThat(active.status()).isEqualTo(ExportJobStatus.PROCESSING);
        assertThat(complete.status()).isEqualTo(ExportJobStatus.COMPLETED);
        assertThat(complete.artifact()).isEqualTo(artifact());
        assertThat(complete.snapshotRef()).isEqualTo(initial.snapshotRef());
        assertThat(complete.failure()).isNull();
        assertThat(complete.leaseToken()).isNull();
    }

    @Test
    void completionCannotSkipProcessing() {
        assertThatThrownBy(() -> pending().complete(new ExportLease(UUID.randomUUID(), 1), artifact(), now))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void terminalStatesCannotBeOverwritten() {
        ExportJob active = active();
        ExportLease owner = active.activeLease();
        for (ExportJob terminal : new ExportJob[]{active.complete(owner, artifact(), now),
                active.fail(owner, ExportFailure.RENDER_FAILED, now)}) {
            assertThatThrownBy(() -> terminal.claim(UUID.randomUUID(), now, Duration.ofSeconds(10), 3))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> terminal.complete(owner, artifact(), now))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> terminal.fail(owner, ExportFailure.INTERNAL_FAILURE, now))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(terminal.leaseExpiresAt()).isNull();
        }
    }

    @Test
    void rejectsMissingResultsAndBackwardsTime() {
        ExportJob active = active();
        assertThatThrownBy(() -> active.complete(active.activeLease(), null, now))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> active.fail(active.activeLease(), null, now))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> active.complete(active.activeLease(), artifact(), now.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reconstructionCannotBypassStateInvariants() {
        ExportJob j = pending();
        assertThatThrownBy(() -> new ExportJob(j.jobId(), j.diagramId(), j.requestedBy(), j.format(),
                j.snapshotRef(), ExportJobStatus.COMPLETED, now, now, now, null, null, 1, null, null, null))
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
        Map<String, ExportContent> objects = new HashMap<>();
        ExportStorage storage = (id, lease, content) -> {
            String key = "exports/" + id + "/" + lease.attempt() + "/result.json";
            objects.putIfAbsent(key, content);
            return new ExportArtifact(key, content.contentType(), content.bytes().length);
        };
        ExportJob j = active();
        ExportSnapshot s = new ExportSnapshot(j.snapshotRef(), j.diagramId(), 0, "Test", DiagramData.EMPTY, now);
        ExportContent content = renderer.render(s, j.format());
        ExportArtifact result = storage.store(j.jobId(), j.activeLease(), content);
        assertThat(storage.store(j.jobId(), j.activeLease(), content)).isEqualTo(result);
        assertThat(objects).hasSize(1);
        assertThat(j.complete(j.activeLease(), result, now).artifact()).isEqualTo(result);
    }

    @Test
    void failingFakeDoesNotCompleteJob() {
        ExportRenderer broken = (snapshot, format) -> {
            throw new IllegalStateException("synthetic failure");
        };
        ExportJob active = active();
        ExportSnapshot s = new ExportSnapshot(active.snapshotRef(), active.diagramId(), 0, "Test", DiagramData.EMPTY, now);
        assertThatThrownBy(() -> broken.render(s, active.format())).isInstanceOf(IllegalStateException.class);
        assertThat(active.status()).isEqualTo(ExportJobStatus.PROCESSING);
        assertThat(active.fail(active.activeLease(), ExportFailure.RENDER_FAILED, now).status())
                .isEqualTo(ExportJobStatus.FAILED);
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
