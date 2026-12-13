package com.diagramio.config;

import com.diagramio.api.CurrentUser;
import com.diagramio.domain.access.Caller;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Tài liệu OpenAPI. Mặc định mọi endpoint nhận JWT (bearerAuth) hoặc token chia sẻ (shareToken);
 * endpoint công khai đánh dấu @SecurityRequirements() để bỏ yêu cầu này.
 */
@Configuration
public class OpenApiConfig {

    public static final String BEARER_AUTH = "bearerAuth";
    public static final String SHARE_TOKEN = "shareToken";

    static {
        // Caller và @CurrentUser do CallerArgumentResolver cấp từ token, không phải tham số client gửi
        SpringDocUtils.getConfig()
                .addRequestWrapperToIgnore(Caller.class)
                .addAnnotationsToIgnore(CurrentUser.class);
    }

    @Bean
    public org.springdoc.core.customizers.OpenApiCustomizer httpBodyLimitResponses() {
        return api -> api.getPaths().values().forEach(path -> path.readOperations().stream()
                .filter(operation -> operation.getRequestBody() != null)
                .forEach(operation -> operation.getResponses().addApiResponse("413",
                        new io.swagger.v3.oas.models.responses.ApiResponse()
                                .description("Tổng HTTP body vượt giới hạn cấu hình (mặc định 8 MiB); khác với data 2 MiB trả 400")
                                .content(new io.swagger.v3.oas.models.media.Content().addMediaType("application/json",
                                        new io.swagger.v3.oas.models.media.MediaType().schema(
                                                new io.swagger.v3.oas.models.media.Schema<>().$ref("#/components/schemas/ErrorResponse")))))));
    }

    @Bean
    public OpenAPI openApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("DiagramIO API")
                        .version("v1")
                        .description("REST API cho dịch vụ vẽ sơ đồ UML/ERD trực tuyến. "
                                + "Đăng nhập lấy access token (bearerAuth), hoặc dùng token của link chia sẻ "
                                + "qua header X-Share-Token (shareToken) để xem/sửa sơ đồ được chia sẻ."))
                // URL tương đối: Swagger UI gọi đúng host đang mở nó (máy dev, Docker, sau proxy),
                // và docs/openapi.yaml xuất lại không phụ thuộc cổng đang chạy
                .servers(List.of(new Server().url("/").description("Cùng host với Swagger UI")))
                .components(new Components()
                        .addSecuritySchemes(BEARER_AUTH, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT"))
                        .addSecuritySchemes(SHARE_TOKEN, new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-Share-Token")
                                .description("Token của link chia sẻ (view/edit), lấy từ POST /api/v1/diagrams/{id}/shares. "
                                        + "Token hết hạn khi now >= expiresAt. Header hết hạn bị bỏ qua; JWT và quyền xem sơ đồ công khai vẫn áp dụng.")))
                // Hai mục riêng = một trong hai là đủ
                .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH))
                .addSecurityItem(new SecurityRequirement().addList(SHARE_TOKEN));
    }
}
