package com.diagramio.api.diagram;

import com.diagramio.api.CurrentUser;
import com.diagramio.api.diagram.dto.CreateDiagramRequest;
import com.diagramio.api.diagram.dto.DiagramPageResponse;
import com.diagramio.api.diagram.dto.DiagramResponse;
import com.diagramio.api.diagram.dto.UpdateDiagramRequest;
import com.diagramio.api.dto.ErrorResponse;
import com.diagramio.config.OpenApiConfig;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.diagram.CreateDiagramCommand;
import com.diagramio.domain.diagram.DeleteDiagramCommand;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandService;
import com.diagramio.domain.diagram.DiagramCursor;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramQueryService;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.diagram.OwnerDiagramsCursorQuery;
import com.diagramio.domain.diagram.OwnerDiagramsQuery;
import com.diagramio.domain.diagram.PublicDiagramsCursorQuery;
import com.diagramio.domain.diagram.PublicDiagramsQuery;
import com.diagramio.domain.diagram.UpdateDiagramCommand;
import com.diagramio.domain.exception.InvalidInputException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
@RequestMapping("/api/v1/diagrams")
@Tag(name = "Diagrams", description = "Quản lý sơ đồ UML/ERD: tạo, xem, sửa (optimistic locking), xóa")
@ApiResponse(responseCode = "400", description = "Dữ liệu không hợp lệ",
        content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
@ApiResponse(responseCode = "401", description = "Chưa đăng nhập",
        content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
public class DiagramController {

    private final DiagramCommandService commandService;
    private final DiagramQueryService queryService;

    public DiagramController(DiagramCommandService commandService, DiagramQueryService queryService) {
        this.commandService = commandService;
        this.queryService = queryService;
    }

    @GetMapping
    @Operation(summary = "Danh sách sơ đồ của tôi",
            description = "Lọc theo loại UML hoặc ERD, tìm theo tên, phân trang với size tối đa 100. "
                    + "Hỗ trợ chế độ offset qua page hoặc keyset cursor qua pagination=cursor hay cursor để bỏ qua chi phí đếm tổng.")
    @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
    @ApiResponse(responseCode = "200", description = "Một trang danh sách sơ đồ (không kèm data)")
    public DiagramPageResponse getMyDiagrams(
            @Parameter(description = "Tìm theo tên (không phân biệt hoa thường)") @RequestParam(required = false) String title,
            @Parameter(description = "UML hoặc ERD") @RequestParam(required = false) String diagramType,
            @Parameter(description = "Chỉ số trang từ 0 ở chế độ offset") @RequestParam(required = false) Integer page,
            @RequestParam(defaultValue = "20") int size,
            @Parameter(description = "Con trỏ trang tiếp theo lấy từ nextCursor, truyền rỗng cho trang đầu chế độ cursor")
            @RequestParam(required = false) String cursor,
            @Parameter(description = "Chế độ phân trang: offset mặc định hoặc cursor")
            @RequestParam(required = false) String pagination,
            @CurrentUser UUID ownerId) {
        DiagramType typeFilter = diagramType == null || diagramType.isBlank() ? null : DiagramType.from(diagramType);
        if (useCursorPagination(page, cursor, pagination)) {
            DiagramCursor parsedCursor = DiagramCursor.decodeOptional(cursor);
            return DiagramPageResponse.fromCursor(
                    queryService.getDiagramsByOwnerCursor(
                            new OwnerDiagramsCursorQuery(ownerId, typeFilter, title, parsedCursor, size)),
                    size);
        }
        int resolvedPage = page == null ? 0 : page;
        return DiagramPageResponse.fromOffset(
                queryService.getDiagramsByOwner(
                        new OwnerDiagramsQuery(ownerId, typeFilter, title, resolvedPage, size)),
                resolvedPage, size);
    }

    @PostMapping
    @Operation(summary = "Tạo sơ đồ mới",
            description = "Sơ đồ mới luôn riêng tư, data mặc định {\"nodes\": [], \"edges\": []}. Người tạo là owner.")
    @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
    @ApiResponse(responseCode = "201", description = "Đã tạo sơ đồ")
    public ResponseEntity<DiagramResponse> create(
            @Valid @RequestBody CreateDiagramRequest request,
            @CurrentUser UUID ownerId) {
        Diagram created = commandService.createDiagram(
                new CreateDiagramCommand(request.title(), DiagramType.from(request.diagramType()), ownerId));
        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(created.getId())
                .toUri();
        return ResponseEntity.created(location).body(DiagramResponse.from(created));
    }

    @GetMapping("/public")
    @Operation(summary = "Danh sách sơ đồ công khai",
            description = "Không cần đăng nhập. Hỗ trợ chế độ offset qua page hoặc keyset cursor qua pagination=cursor hay cursor.")
    @SecurityRequirements
    @ApiResponse(responseCode = "200", description = "Một trang danh sách sơ đồ công khai (không kèm data)")
    public DiagramPageResponse getPublicDiagrams(
            @Parameter(description = "Chỉ số trang từ 0 ở chế độ offset") @RequestParam(required = false) Integer page,
            @RequestParam(defaultValue = "20") int size,
            @Parameter(description = "Con trỏ trang tiếp theo lấy từ nextCursor, truyền rỗng cho trang đầu chế độ cursor")
            @RequestParam(required = false) String cursor,
            @Parameter(description = "Chế độ phân trang: offset mặc định hoặc cursor")
            @RequestParam(required = false) String pagination) {
        if (useCursorPagination(page, cursor, pagination)) {
            DiagramCursor parsedCursor = DiagramCursor.decodeOptional(cursor);
            return DiagramPageResponse.fromCursor(
                    queryService.getPublicDiagramsCursor(new PublicDiagramsCursorQuery(parsedCursor, size)), size);
        }
        int resolvedPage = page == null ? 0 : page;
        return DiagramPageResponse.fromOffset(
                queryService.getPublicDiagrams(new PublicDiagramsQuery(resolvedPage, size)), resolvedPage, size);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Chi tiết sơ đồ kèm data",
            description = "Sơ đồ công khai: ai cũng xem được. Riêng tư: owner hoặc người có link chia sẻ (view/edit).")
    @ApiResponse(responseCode = "200", description = "Chi tiết sơ đồ")
    @ApiResponse(responseCode = "403", description = "Không có quyền xem",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Không tìm thấy sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public DiagramResponse getById(@PathVariable UUID id, Caller caller) {
        return DiagramResponse.from(queryService.getDiagramById(id, caller));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Cập nhật sơ đồ",
            description = "Owner hoặc người có link edit. Bắt buộc gửi version đang thấy; lệch thì 409. "
                    + "data phải là object có mảng nodes và edges, tối đa 2 MB. Chỉ owner đổi được isPublic.")
    @ApiResponse(responseCode = "200", description = "Đã cập nhật, version tăng 1")
    @ApiResponse(responseCode = "403", description = "Không có quyền sửa",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Không tìm thấy sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "409", description = "Sơ đồ đã bị người khác sửa (version lệch)",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public DiagramResponse update(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateDiagramRequest request,
            Caller caller) {
        return DiagramResponse.from(commandService.updateDiagram(
                new UpdateDiagramCommand(
                        id,
                        request.title(),
                        DiagramType.from(request.diagramType()),
                        DiagramData.of(request.data().toString()),
                        request.isPublic(),
                        caller,
                        request.version())));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Xóa sơ đồ", description = "Chỉ owner.")
    @SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
    @ApiResponse(responseCode = "204", description = "Đã xóa")
    @ApiResponse(responseCode = "403", description = "Không phải owner",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "404", description = "Không tìm thấy sơ đồ",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<Void> delete(@PathVariable UUID id, Caller caller) {
        commandService.deleteDiagram(new DeleteDiagramCommand(id, caller));
        return ResponseEntity.noContent().build();
    }

    private static boolean useCursorPagination(Integer page, String cursor, String pagination) {
        boolean hasPaginationParam = pagination != null && !pagination.isBlank();
        boolean useCursor;
        if (hasPaginationParam) {
            String normalized = pagination.trim();
            if ("cursor".equalsIgnoreCase(normalized)) {
                useCursor = true;
            } else if ("offset".equalsIgnoreCase(normalized)) {
                useCursor = false;
            } else {
                throw new InvalidInputException("pagination must be offset or cursor");
            }
        } else {
            useCursor = cursor != null;
        }

        if (useCursor && page != null) {
            throw new InvalidInputException("Cannot combine page and cursor pagination");
        }
        if (!useCursor && cursor != null) {
            throw new InvalidInputException("Cannot specify cursor with offset pagination");
        }
        return useCursor;
    }
}
