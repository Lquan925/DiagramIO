package com.diagramio.domain.exception;

/** Lỗi khi chuyển đổi snapshot sơ đồ sang định dạng xuất (JSON/SVG/PNG). */
public class ExportRenderException extends DomainException {

    public ExportRenderException(String message) {
        super(message);
    }
}
