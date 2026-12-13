package com.diagramio.domain.export;

/** Proposal for Manh: no production implementation or supported-format promise yet. */
public interface ExportRenderer {
    ExportContent render(ExportSnapshot snapshot, ExportFormat format);
}
