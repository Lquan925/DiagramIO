package com.diagramio.api.version;

import com.diagramio.api.dto.ErrorResponse;
import com.diagramio.api.dto.PageResponse;
import com.diagramio.api.version.dto.CreateVersionRequest;
import com.diagramio.api.version.dto.DiagramVersionResponse;
import com.diagramio.api.version.dto.DiagramVersionSummaryResponse;
import com.diagramio.api.version.dto.RestoreVersionResponse;
import com.diagramio.api.version.dto.RestoreVersionRequest;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.version.CreateVersionCommand;
import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionCommandService;
import com.diagramio.domain.version.DiagramVersionQueryService;
import com.diagramio.domain.version.RestoreVersionCommand;
import com.diagramio.domain.version.VersionDetailQuery;
import com.diagramio.domain.version.VersionHistoryQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
@RequestMapping("/api/v1/diagrams/{id}/versions")
@Tag(name = "Diagram versions", description = "Lịch sử phiên bản (snapshot bất biến) và khôi phục sơ đồ")
@ApiResponse(responseCode = "401", description = "Chưa đăng nhập",
        content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
@ApiResponse(responseCode = "403", description = "Không đủ quyền với sơ đồ",
        content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
@ApiResponse(responseCode = "404", description = "Không tìm thấy sơ đồ hoặc phiên bản",
        content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
public class DiagramVersionController {

    private final DiagramVersionCommandService commandService;
    private final DiagramVersionQueryService queryService;

    public DiagramVersionController(DiagramVersionCommandService commandService,
                                    DiagramVersionQueryService queryService) {
        this.commandService = commandService;
        this.queryService = queryService;
    }

    @GetMapping
    @Operation(summary = "Lịch sử phiên bản có phân trang (mới nhất trước)",
            description = "Owner hoặc link view/edit. page bắt đầu từ 0, size 1..100. "
                    + "Response đổi từ array sang PageResponse. Ví dụ: /api/v1/diagrams/{id}/versions?page=0&size=10. "
                    + "Phiên bản mới có thể dịch chuyển ranh giới giữa các request.")
    @ApiResponse(responseCode = "200", description = "Trang metadata, không kèm snapshot data; trang vượt dữ liệu có content rỗng")
    @ApiResponse(responseCode = "400", description = "page âm, size ngoài 1..100 hoặc tham số sai kiểu",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public PageResponse<DiagramVersionSummaryResponse> list(
            @PathVariable("id") UUID diagramId, Caller caller,
            @Parameter(description = "Trang từ 0", schema = @Schema(minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Số mục mỗi trang", schema = @Schema(minimum = "1", maximum = "100", defaultValue = "10"))
            @RequestParam(defaultValue = "10") int size) {
        var result = queryService.listVersions(new VersionHistoryQuery(diagramId, caller, page, size));
        int totalPages = (int) (result.totalElements() / size + (result.totalElements() % size == 0 ? 0 : 1));
        return new PageResponse<>(result.content().stream()
                .map(DiagramVersionSummaryResponse::from).toList(), page, size, result.totalElements(), totalPages);
    }

    @PostMapping
    @Operation(summary = "Lưu snapshot dữ liệu hiện tại kèm ghi chú", description = "Owner hoặc editor.")
    @ApiResponse(responseCode = "201", description = "Đã tạo phiên bản")
    @ApiResponse(responseCode = "400", description = "Ghi chú quá 255 ký tự",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "409", description = "Sơ đồ đã bị sửa sau version client gửi lên, "
            + "hoặc có phiên bản khác được lưu cùng lúc; tải lại rồi thử lại",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<DiagramVersionResponse> create(@PathVariable("id") UUID diagramId,
                                                         @Valid @RequestBody(required = false)
                                                         CreateVersionRequest request,
                                                         Caller caller) {
        String note = request == null ? null : request.note();
        Integer expectedVersion = request == null ? null : request.version();
        DiagramVersion version = commandService.createVersion(
                new CreateVersionCommand(diagramId, note, expectedVersion, caller));
        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{versionId}")
                .buildAndExpand(version.id())
                .toUri();
        return ResponseEntity.created(location).body(DiagramVersionResponse.from(version));
    }

    @GetMapping("/{version_id}")
    @Operation(summary = "Chi tiết cấu trúc JSON của một phiên bản",
            description = "Owner hoặc người có link chia sẻ view/edit.")
    @ApiResponse(responseCode = "200", description = "Chi tiết phiên bản")
    public DiagramVersionResponse get(@PathVariable("id") UUID diagramId, @PathVariable("version_id") UUID versionId,
                                      Caller caller) {
        return DiagramVersionResponse.from(
                queryService.getVersion(new VersionDetailQuery(diagramId, versionId, caller)));
    }

    @PostMapping("/{version_id}/restore")
    @Operation(summary = "Khôi phục sơ đồ về phiên bản đã chọn",
            description = "Owner hoặc editor. Trạng thái hiện tại được tự động lưu thành một snapshot sao lưu "
                    + "trước khi ghi đè; version của sơ đồ tăng thêm 1. Body bắt buộc expectedVersion từ GET diagram.")
    @ApiResponse(responseCode = "200", description = "Đã khôi phục")
    @ApiResponse(responseCode = "409", description = "expectedVersion lệch version hiện tại; tải lại sơ đồ trước khi thử lại",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "400", description = "Body thiếu hoặc expectedVersion không phải số nguyên không âm",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public RestoreVersionResponse restore(@PathVariable("id") UUID diagramId, @PathVariable("version_id") UUID versionId,
                                          @Valid @RequestBody RestoreVersionRequest request, Caller caller) {
        return RestoreVersionResponse.from(
                commandService.restore(
                        new RestoreVersionCommand(diagramId, versionId, request.expectedVersion(), caller)));
    }
}
