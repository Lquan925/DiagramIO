package com.diagramio.api.export;

import com.diagramio.api.dto.ErrorResponse;
import com.diagramio.config.OpenApiConfig;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.export.DiagramDownloadService;
import com.diagramio.domain.export.ExportFormat;
import com.diagramio.domain.export.ExportQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Exports", description = "Cấp Valet Key (Pre-signed URL) tải trực tiếp sơ đồ và kết quả xuất từ object storage")
public class ExportController {

    private final DiagramDownloadService downloadService;
    private final ExportQueryService exportQueryService;

    public ExportController(DiagramDownloadService downloadService, ExportQueryService exportQueryService) {
        this.downloadService = downloadService;
        this.exportQueryService = exportQueryService;
    }

    @GetMapping("/diagrams/{id}/download-url")
    @Operation(
            summary = "Cấp Pre-signed URL tải trực tiếp sơ đồ",
            description = "Kiểm tra quyền xem qua DiagramAccess (sơ đồ công khai, owner hoặc X-Share-Token còn hạn) rồi cấp Valet Key GET ngắn hạn để client tải trực tiếp từ object storage."
    )
    @SecurityRequirements({
            @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH),
            @SecurityRequirement(name = OpenApiConfig.SHARE_TOKEN)
    })
    @ApiResponse(responseCode = "200", description = "Cấp URL tải trực tiếp thành công")
    @ApiResponse(responseCode = "400", description = "Định dạng export không hợp lệ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "401", description = "Sơ đồ riêng tư và người gọi chưa xác thực",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "403", description = "Không có quyền xem sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Không tìm thấy sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "503", description = "Object storage tạm thời không khả dụng",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<DownloadUrlResponse> getDownloadUrl(
            @PathVariable("id") UUID diagramId,
            @Parameter(description = "Định dạng tải về", schema = @Schema(allowableValues = {"json", "svg", "png"}, defaultValue = "json"))
            @RequestParam(defaultValue = "json") String format,
            Caller caller) {
        return ResponseEntity.ok(DownloadUrlResponse.fromDomain(
                downloadService.issueDownloadUrl(diagramId, ExportFormat.from(format), caller)));
    }

    @GetMapping("/exports/{jobId}")
    @Operation(
            summary = "Tra kết quả export job kèm Pre-signed URL",
            description = "Kiểm tra quyền xem sơ đồ hiện tại qua DiagramAccess; nếu job đã COMPLETED thì cấp Pre-signed URL GET ngắn hạn."
    )
    @SecurityRequirements({
            @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH),
            @SecurityRequirement(name = OpenApiConfig.SHARE_TOKEN)
    })
    @ApiResponse(responseCode = "200", description = "Trạng thái export job và URL tải nếu đã hoàn tất")
    @ApiResponse(responseCode = "401", description = "Sơ đồ riêng tư và người gọi chưa xác thực",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "403", description = "Không có quyền xem sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Không tìm thấy export job hoặc sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "503", description = "Object storage tạm thời không khả dụng",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<ExportJobResponse> getExportJob(
            @PathVariable UUID jobId,
            Caller caller) {
        return ResponseEntity.ok(ExportJobResponse.fromDomain(
                exportQueryService.getExportJob(jobId, caller)));
    }
}
