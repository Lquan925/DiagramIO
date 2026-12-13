package com.diagramio.domain.export;

/** Port chuyển đổi snapshot sơ đồ sang nội dung xuất (JSON/SVG/PNG), cô lập thư viện render khỏi domain. */
@FunctionalInterface
public interface ExportRenderer {

    ExportContent render(ExportSnapshot snapshot, ExportFormat format);
}
