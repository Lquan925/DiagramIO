package com.diagramio.domain.export;

import java.util.UUID;

/** Proposal: repeated writes for a job must resolve to the same logical artifact.
 * Adapter failures need translation; retry classification is still pending with Phong/Manh.
 */
public interface ExportStorage {
    ExportArtifact store(UUID jobId, ExportContent content);
}
