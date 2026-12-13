package com.diagramio.api.user;

import com.diagramio.api.CurrentUser;
import com.diagramio.api.dto.ErrorResponse;
import com.diagramio.api.user.dto.ChangePasswordRequest;
import com.diagramio.api.user.dto.UserResponse;
import com.diagramio.config.OpenApiConfig;
import com.diagramio.domain.user.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/users/me")
@Tag(name = "Users", description = "Tài khoản của người đang đăng nhập")
@SecurityRequirement(name = OpenApiConfig.BEARER_AUTH)
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    @GetMapping
    @Operation(summary = "Lấy thông tin cá nhân")
    @ApiResponse(responseCode = "200", description = "Thông tin tài khoản")
    @ApiResponse(responseCode = "401", description = "Chưa đăng nhập (chỉ cầm token chia sẻ là chưa đủ)",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public UserResponse me(@CurrentUser UUID userId) {
        return UserResponse.from(userService.getById(userId));
    }

    @PatchMapping("/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Đổi mật khẩu (yêu cầu mật khẩu cũ)",
            description = "Đổi mật khẩu và thu hồi toàn bộ refresh token của tài khoản trên mọi phiên đăng nhập "
                    + "trong cùng một transaction. Refresh token cũ trả 401 khi làm mới; đăng nhập bằng mật khẩu mới "
                    + "để nhận token mới. Access token đã cấp vẫn có hiệu lực đến khi hết hạn. "
                    + "Mật khẩu cũ sai hoặc dữ liệu không hợp lệ không làm thay đổi mật khẩu hay thu hồi token.")
    @ApiResponse(responseCode = "204", description = "Đã đổi mật khẩu và thu hồi toàn bộ refresh token của tài khoản")
    @ApiResponse(responseCode = "400", description = "Mật khẩu cũ sai hoặc mật khẩu mới ngoài 8-72 ký tự",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "401", description = "Chưa đăng nhập (chỉ cầm token chia sẻ là chưa đủ)",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public void changePassword(@CurrentUser UUID userId,
                               @Valid @RequestBody ChangePasswordRequest request) {
        userService.changePassword(userId, request.currentPassword(), request.newPassword());
    }
}
