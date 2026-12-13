package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.diagramio.domain.export.ExportArtifact;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportJob;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class InMemoryExportJobRepositoryTest {

    private final Instant now = Instant.parse("2026-12-13T10:00:00Z");

    @Test
    void enforcesUniqueInsertAndAtomicCompareAndSetReplace() {
        InMemoryExportJobRepository repo = new InMemoryExportJobRepository();
        UUID jobId = UUID.randomUUID();
        ExportJob pending = ExportJob.pending(jobId, UUID.randomUUID(), UUID.randomUUID(),
                ExportFormat.JSON, UUID.randomUUID(), now);

        repo.insert(pending);
        assertThat(repo.findById(jobId)).contains(pending);
        assertThatThrownBy(() -> repo.insert(pending)).isInstanceOf(IllegalStateException.class);

        ExportJob processing = pending.start(now.plusSeconds(1));
        assertThat(repo.replace(pending, processing)).isTrue();
        assertThat(repo.replace(pending, processing)).isFalse();

        ExportJob completed = processing.complete(
                new ExportArtifact("exports/" + jobId + ".json", "application/json", 10L),
                now.plusSeconds(2));
        assertThat(repo.replace(processing, completed)).isTrue();
        assertThat(repo.findById(jobId)).contains(completed);
    }
}
