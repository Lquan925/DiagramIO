package com.diagramio.api.export;

import com.diagramio.domain.export.DiagramDownloadUrl;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

@Schema(description = "Valet Key tải trực tiếp sơ đồ từ object storage")
public record DownloadUrlResponse(
        @Schema(description = "Mã định danh sơ đồ")
        UUID diagramId,
        @Schema(description = "Phiên bản nội dung của sơ đồ")
        int version,
        @Schema(description = "Định dạng xuất (json, svg, png)", example = "json")
        String format,
        @Schema(description = "Pre-signed URL chỉ cấp quyền GET trong thời gian ngắn")
        String downloadUrl,
        @Schema(description = "Thời điểm hết hạn của URL (UTC)")
        Instant expiresAt,
        @Schema(description = "Số giây còn hiệu lực của URL")
        long expiresInSeconds,
        @Schema(description = "MIME Content-Type của tệp tải về")
        String contentType,
        @Schema(description = "Kích thước tệp theo byte")
        long sizeBytes) {

    public static DownloadUrlResponse fromDomain(DiagramDownloadUrl value) {
        return new DownloadUrlResponse(
                value.diagramId(),
                value.version(),
                value.format().name().toLowerCase(Locale.ROOT),
                value.downloadUrl(),
                value.expiresAt(),
                value.expiresInSeconds(),
                value.contentType(),
                value.sizeBytes());
    }
}
