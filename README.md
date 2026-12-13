# DiagramIO

DiagramIO là backend REST API (JSON) cho một web vẽ sơ đồ UML và ERD trực tuyến: quản lý tài khoản, lưu trữ sơ đồ, lịch sử phiên bản và chia sẻ sơ đồ qua link. Đây là bài tập lớn môn Kiến trúc phần mềm, pha 1. Bản này là baseline, ưu tiên chạy đúng và đơn giản; hiệu năng được đo trên Kaggle CPU để làm mốc so sánh cho pha 2.

| Thành viên        | Phụ trách                                                         |
| ------------------- | ------------------------------------------------------------------- |
| Lê Hồng Quân     | Truy vấn danh sách sơ đồ và database                         |
| Phạm Tuấn Phong   | Xác thực, bảo mật và giám sát                                |
| Nguyễn Thùy Trang | Dữ liệu JSON, lịch sử phiên bản và môi trường triển khai |
| Trần Đức Mạnh   | Cache và chia sẻ sơ đồ                                         |

## 1. Bài toán và phạm vi

Sinh viên công nghệ thường xuyên vẽ sơ đồ UML và ERD khi làm đồ án. Mỗi bản vẽ có cấu trúc riêng, cần lưu lại lịch sử chỉnh sửa và chia sẻ cho người khác xem hoặc cùng sửa. Hệ thống có hai loại người dùng:

- **Khách (chưa đăng nhập):** xem sơ đồ công khai; xem hoặc sửa sơ đồ qua link chia sẻ, tùy quyền của link.
- **Người dùng đã đăng nhập:** tạo, sửa, xóa sơ đồ của mình; lưu và khôi phục phiên bản; tạo và quản lý link chia sẻ.

Bốn đối tượng chính là User (tài khoản), Diagram (tên, loại UML/ERD, dữ liệu JSON gồm `nodes` và `edges`, trạng thái công khai, chủ sở hữu, `version`), Diagram Version (bản chụp cố định của dữ liệu sơ đồ kèm ghi chú) và Diagram Share (link chia sẻ bằng token với quyền `view` hoặc `edit`).

Pha 1 làm: đăng ký, đăng nhập bằng JWT; quản lý sơ đồ; lịch sử phiên bản và khôi phục; chia sẻ công khai và qua link; chống ghi đè bằng optimistic locking; tài liệu OpenAPI; đóng gói Docker.

Pha 1 không làm: giao diện frontend và canvas; cộng tác thời gian thực (WebSocket, CRDT); đăng nhập qua bên thứ ba; khôi phục mật khẩu qua email; xuất file PNG/SVG/PDF; mẫu sơ đồ.

## 2. Công nghệ

| Thành phần          | Lựa chọn                                              |
| --------------------- | ------------------------------------------------------- |
| Ngôn ngữ, framework | Java 21, Spring Boot 3.4 (Web, Validation, Security)    |
| CSDL                  | PostgreSQL 15, Spring Data JPA, Flyway quản lý schema |
| Xác thực            | JWT (jjwt), BCrypt, refresh token lưu dạng SHA-256    |
| Tài liệu API        | springdoc-openapi (Swagger UI)                          |
| Đóng gói           | Docker, Docker Compose                                  |
| Kiểm thử            | JUnit 5, Mockito, MockMvc, Testcontainers, ArchUnit     |

## 3. Kiến trúc

Ứng dụng chia thành ba tầng. Phụ thuộc chỉ đi theo một chiều: tầng API và tầng truy cập dữ liệu đều phụ thuộc vào tầng nghiệp vụ, còn tầng nghiệp vụ không phụ thuộc vào ai.

| Tầng               | Package            | Vai trò                                                                                                       | Được dùng                    |
| ------------------- | ------------------ | -------------------------------------------------------------------------------------------------------------- | -------------------------------- |
| API                 | `api`            | Controller, DTO, kiểm tra đầu vào, `GlobalExceptionHandler` đổi ngoại lệ nghiệp vụ thành mã HTTP | Spring Web                       |
| Nghiệp vụ         | `domain`         | Model, service, interface repository, ngoại lệ nghiệp vụ, luật phân quyền                               | Chỉ Java thuần                 |
| Truy cập dữ liệu | `infrastructure` | Entity JPA, Spring Data repository, adapter cài đặt interface của domain, BCrypt, JWT, filter xác thực   | Spring Data JPA, Spring Security |
| Lắp ghép          | `config`         | Tạo service của domain bằng `@Bean`, cấu hình bảo mật và OpenAPI                                     | Spring                           |

Tầng nghiệp vụ không import Spring, JPA hay Servlet (không có `@Service`, `@Entity`, `@Transactional`). Quy tắc này được `ArchitectureTest` (ArchUnit) kiểm tra mỗi lần chạy test.

Trong mỗi tầng, code được chia theo tính năng:

```
src/main/java/com/diagramio/
├── api/             auth, user, diagram, version, share (mỗi phần có controller và dto/), dto/ dùng chung
├── domain/          auth, user, diagram, version, share, access (Caller, ShareRole), exception
├── infrastructure/  auth, user, diagram, version, share (entity, JpaRepository, RepositoryAdapter), security
└── config/          AuthConfig, DiagramConfig, DiagramVersionConfig, ShareConfig, SecurityConfig, OpenApiConfig
src/main/resources/db/migration/   V1__create_tables.sql, V2__seed_sample_user.sql, V3__create_refresh_tokens.sql
```

Một số điểm thiết kế chính:

- Xác thực nằm trong hai filter thay vì lặp lại ở từng endpoint. Filter JWT đọc `Authorization: Bearer <token>`, filter thứ hai đọc `X-Share-Token` của link chia sẻ. Hai filter không tự chặn request; việc trả 401 do `SecurityConfig` quyết định.
- Thông tin người gọi được gom vào `Caller` (người dùng đăng nhập và/hoặc link chia sẻ). Mọi luật quyền nằm trong `Caller` với bốn hàm `canView`, `canViewHistory`, `canEdit`, `canManage`, nên service không cần biết người gọi đến bằng cách nào. Controller không tự đọc thông tin xác thực mà nhận sẵn tham số `Caller` (khách nếu không đăng nhập, không có link) hoặc `@CurrentUser UUID` (endpoint cần tài khoản, thiếu thì 401).
- Transaction được truyền vào domain qua interface `TransactionRunner`; tầng infrastructure cài đặt bằng `TransactionTemplate`. Nhờ vậy service vẫn là Java thuần mà vẫn bọc được nhiều bước trong một transaction (làm mới token, lưu và khôi phục phiên bản). Khi nào cần transaction được ghi thành quy tắc trong `AGENTS.md`.
- Quyền trên sơ đồ được kiểm tra ở một chỗ: `DiagramAccess.require(id, caller, Permission)` trả 404, 401 hoặc 403 thống nhất cho mọi module.
- Dữ liệu sơ đồ là kiểu `DiagramData` (kiểm tra cấu trúc và 2 MB khi tạo từ request), loại sơ đồ là enum `DiagramType`. `Diagram` tách metadata (`updateMetadata`) khỏi nội dung (`replaceContent`); mọi thay đổi nội dung, kể cả khôi phục phiên bản, đi qua `replaceContent`. Đây là chỗ nối cho pha 2 (sửa theo thao tác, sự kiện, cache).
- Chống ghi đè khi nhiều người cùng sửa bằng optimistic locking (`@Version`). Lưu và khôi phục phiên bản khóa dòng sơ đồ (`SELECT ... FOR UPDATE`) để các yêu cầu đồng thời xếp hàng.
- Schema CSDL do Flyway quản lý, Hibernate chỉ kiểm tra schema khớp với entity (`ddl-auto: validate`). CSDL gồm năm bảng: `users`, `refresh_tokens`, `diagrams`, `diagram_versions`, `diagram_shares`.

## 4. Đặc tả API

Mọi endpoint có tiền tố `/api/v1`. Đặc tả đầy đủ (request, response, mã lỗi) nằm trong [docs/openapi.yaml](docs/openapi.yaml); khi app đang chạy có thể xem và gọi thử trên Swagger UI tại `http://localhost:8080/swagger-ui.html`. Các luồng xử lý phức tạp được vẽ trong [docs/luong-nghiep-vu.md](docs/luong-nghiep-vu.md).

| Nhóm       | Method | Endpoint                                         | Mô tả                                                          | Quyền                                    |
| ----------- | ------ | ------------------------------------------------ | ---------------------------------------------------------------- | ----------------------------------------- |
| Xác thực  | POST   | `/auth/register`                               | Đăng ký tài khoản                                           | Công khai                                |
|             | POST   | `/auth/login`                                  | Đăng nhập, nhận access token và refresh token               | Công khai                                |
|             | POST   | `/auth/refresh-token`                          | Đổi refresh token lấy cặp token mới                         | Công khai                                |
|             | POST   | `/auth/logout`                                 | Thu hồi refresh token                                           | Đăng nhập                              |
|             | GET    | `/users/me`                                    | Thông tin cá nhân                                             | Đăng nhập                              |
|             | PATCH  | `/users/me/password`                           | Đổi mật khẩu và thu hồi toàn bộ refresh token, cần mật khẩu cũ | Đăng nhập                              |
| Sơ đồ    | GET    | `/diagrams`                                    | Sơ đồ của tôi: lọc theo loại, tìm theo tên, phân trang | Đăng nhập                              |
|             | POST   | `/diagrams`                                    | Tạo sơ đồ mới                                               | Đăng nhập                              |
|             | GET    | `/diagrams/public`                             | Danh sách sơ đồ công khai                                   | Công khai                                |
|             | GET    | `/diagrams/{id}`                               | Chi tiết sơ đồ kèm dữ liệu                                | Sơ đồ công khai, chủ, hoặc có link |
|             | PUT    | `/diagrams/{id}`                               | Cập nhật sơ đồ, kèm `version`                            | Chủ hoặc link edit                      |
|             | DELETE | `/diagrams/{id}`                               | Xóa sơ đồ                                                    | Chủ                                      |
| Phiên bản | GET    | `/diagrams/{id}/versions`                      | Danh sách phiên bản, mới nhất trước                       | Chủ hoặc có link                       |
|             | POST   | `/diagrams/{id}/versions`                      | Lưu phiên bản mới kèm ghi chú                              | Chủ hoặc link edit                      |
|             | GET    | `/diagrams/{id}/versions/{version_id}`         | Chi tiết một phiên bản                                       | Chủ hoặc có link                       |
|             | POST   | `/diagrams/{id}/versions/{version_id}/restore` | Khôi phục về phiên bản đã chọn                           | Chủ hoặc link edit                      |
| Chia sẻ    | GET    | `/diagrams/{id}/shares`                        | Danh sách link chia sẻ                                         | Chủ                                      |
|             | POST   | `/diagrams/{id}/shares`                        | Tạo link quyền `view` hoặc `edit`                         | Chủ                                      |
|             | PATCH  | `/diagrams/{id}/shares/{share_id}`             | Đổi quyền của link                                           | Chủ                                      |
|             | DELETE | `/diagrams/{id}/shares/{share_id}`             | Thu hồi link                                                    | Chủ                                      |
|             | GET    | `/shares/{token}`                              | Mở link chia sẻ: trả sơ đồ và quyền                      | Công khai                                |
| Hệ thống  | GET    | `/health`                                      | Trạng thái dịch vụ và kết nối CSDL                        | Công khai                                |

Có hai cách xác thực. Người dùng đăng nhập gửi `Authorization: Bearer <accessToken>`. Người cầm link chia sẻ gửi `X-Share-Token: <shareToken>` khi gọi các endpoint `/diagrams/{id}...`, không cần đăng nhập. Gửi cả hai thì được gộp quyền.

Các quy tắc nghiệp vụ chính:

- Mật khẩu băm bằng BCrypt. Access token có hạn 15 phút. Refresh token có hạn 7 ngày, chỉ dùng được một lần và DB chỉ lưu bản băm. Sai email hay sai mật khẩu đều trả cùng một thông báo.
- Sơ đồ mới luôn ở chế độ riêng tư, dữ liệu khởi tạo là `{"nodes": [], "edges": []}`, loại chỉ nhận `UML` hoặc `ERD`.
- Khi cập nhật, client gửi `version` đang thấy. Lệch với CSDL thì trả 409 và dữ liệu giữ nguyên; khớp thì `version` tăng thêm 1. Trường `data` phải là object có mảng `nodes` và `edges`, tối đa 2 MB. Chỉ chủ được đổi `isPublic`.
- Phiên bản đã lưu không sửa được. Khi khôi phục, hệ thống tự lưu một phiên bản sao lưu trạng thái hiện tại rồi mới chép dữ liệu cũ vào, cả hai bước trong một transaction.
- Chỉ chủ quản lý được link chia sẻ. Link `view` cho xem sơ đồ và lịch sử; link `edit` cho sửa thêm sơ đồ, lưu và khôi phục phiên bản. Link bị thu hồi thì mất hiệu lực ngay, mở lại nhận 404.

### Thu hồi refresh token khi đổi mật khẩu

`PATCH /api/v1/users/me/password` vẫn nhận `currentPassword`, `newPassword` và trả `204` khi thành công. Trong cùng một transaction, hệ thống lưu password hash mới và đánh dấu thu hồi mọi refresh token còn hoạt động của tài khoản, trên tất cả phiên đăng nhập và token family. Refresh token cũ, bao gồm token mới nhất sau rotation, trả `401` khi gọi `/api/v1/auth/refresh-token`. Người dùng có thể đăng nhập bằng mật khẩu mới để nhận cặp token mới; refresh token của tài khoản khác không bị ảnh hưởng.

Nếu mật khẩu cũ sai hoặc request không hợp lệ, mật khẩu và refresh token được giữ nguyên. Nếu lưu mật khẩu hoặc thu hồi token gặp lỗi, transaction rollback cả hai thay đổi. Access JWT đã cấp vẫn có hiệu lực đến khi hết hạn; đổi mật khẩu không vô hiệu hóa ngay access token đang có.

Đăng nhập, refresh và đổi mật khẩu đồng bộ bằng khóa dòng người dùng; refresh lấy khóa người dùng trước khóa token. Nhờ đó, token được cấp bởi thao tác chạy trước lần đổi mật khẩu sẽ bị thu hồi, còn thao tác chạy sau phải dùng trạng thái xác thực mới. Không cần migration mới: bảng `refresh_tokens` đã có cột `revoked`, `revoked_at` và index `idx_refresh_tokens_user` trên `user_id`.

Kiểm thử riêng tính năng (JDK 21, Docker đang chạy để thực thi cả PostgreSQL integration và E2E):

```shell
./mvnw "-Dtest=UserServiceTest,AuthServiceTest,UserControllerTest,AuthControllerTest,PasswordChangeIntegrationTest,UserE2eTest,ArchitectureTest" test
```

`PasswordChangeIntegrationTest` kiểm tra thu hồi nhiều phiên, giữ nguyên token người khác, rollback khi lỗi, API thành công/thất bại và tranh chấp với login/refresh. Có thể cấp PostgreSQL riêng cho test này qua `-Ddiagramio.test.jdbc-url`, `-Ddiagramio.test.jdbc-username`, `-Ddiagramio.test.jdbc-password`; test dùng schema ngẫu nhiên rồi xóa schema đó khi kết thúc. Bộ E2E vẫn cần Docker.

Mọi lỗi trả cùng một khung JSON:

```json
{ "timestamp": "2026-10-28T07:30:00Z", "status": 409, "error": "Conflict",
  "message": "Diagram version conflict: requested 1, current 2", "path": "/api/v1/diagrams/..." }
```

| Mã | Khi nào                                                                                                                                                                                                                                                                                                                                      |
| --- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 400 | Thiếu trường, sai định dạng, `title` dài hơn 255 ký tự, `data` sai cấu trúc hoặc quá 2 MB, `size` lớn hơn 100, mật khẩu cũ sai                                                                                                                                                                                       |
| 401 | Chưa xác thực, token sai hoặc hết hạn, sai email hoặc mật khẩu; chỉ cầm `X-Share-Token` khi gọi endpoint cần tài khoản (`/users/me`, đăng xuất, sơ đồ của tôi, quản lý link); bị từ chối trên một sơ đồ khi không có tài khoản lẫn link của sơ đồ đó (ví dụ khách mở sơ đồ riêng tư) |
| 403 | Đã biết người gọi (có tài khoản, hoặc có link của chính sơ đồ đó) nhưng không đủ quyền với sơ đồ |
| 404 | Không tìm thấy sơ đồ, phiên bản, link, đường dẫn; token chia sẻ đã bị thu hồi hoặc hết hạn |
| 405 | Sai method HTTP (header `Allow` liệt kê method hợp lệ) |
| 409 | Lệch `version` khi cập nhật hoặc lưu phiên bản; email hay username đã tồn tại |
| 415 | Sai `Content-Type` (API nhận `application/json`) |
| 429 | Gửi quá số lượng request cho phép trong một khoảng thời gian (Rate Limit) trên các endpoint xác thực (`/auth/login`, `/auth/register`, `/auth/refresh-token`) |
| 503 | `/health` khi mất kết nối CSDL |

## 5. Cách chạy

Chỉ cần Docker để chạy toàn bộ hệ thống. Muốn chạy app từ IDE hoặc chạy test thì cần thêm JDK 21.

Chạy toàn bộ bằng Docker:

```bash
cp .env.example .env            # đổi mật khẩu, JWT_SECRET, cổng nếu cần
docker compose up -d --build    # build image app, chạy PostgreSQL và app
```

App chạy ở `http://localhost:8080` (đổi bằng `APP_PORT`). Flyway tự tạo bảng và tài khoản mẫu `uet@gmail.com` / `uet123456` ở lần chạy đầu. Container app có healthcheck gọi `/api/v1/health`.

Chạy app từ IDE khi đang phát triển: chạy riêng CSDL bằng `docker compose up -d postgres`, rồi chạy `DiagramioApplication` (hoặc `./mvnw spring-boot:run`). App tự đọc file `.env`, nên `SPRING_DATASOURCE_URL` phải trỏ đúng cổng `POSTGRES_PORT`. Hai cách chạy dùng chung cổng 8080, không chạy cùng lúc.

| Biến trong `.env`                                      | Ý nghĩa                                                                           |
| --------------------------------------------------------- | ----------------------------------------------------------------------------------- |
| `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` | Tài khoản và tên CSDL; mật khẩu chỉ có tác dụng ở lần đầu tạo volume |
| `POSTGRES_PORT`, `APP_PORT`                           | Cổng mở ra máy cho CSDL và app                                                  |
| `SPRING_DATASOURCE_*`                                   | Kết nối CSDL khi chạy app từ IDE                                                |
| `JWT_SECRET`                                            | Khóa ký JWT, ít nhất 32 ký tự; bắt buộc đổi khi triển khai thật         |

Thử nhanh bằng `curl`:

```bash
TOKEN=$(curl -s -X POST localhost:8080/api/v1/auth/login -H "Content-Type: application/json" \
  -d '{"email":"uet@gmail.com","password":"uet123456"}' | jq -r .accessToken)
curl -s -X POST localhost:8080/api/v1/diagrams -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"title":"Shop ERD","diagramType":"ERD"}'
```

Một số việc thường làm khác:

- Chạy test: `./mvnw test` (cần Docker đang chạy). Có ba nhóm test:
  - Unit test và test controller (MockMvc): chạy được ở mọi máy.
  - Test CSDL trong `infrastructure` (Testcontainers): không có Docker thì tự bỏ qua.
  - Test E2E hộp đen trong `src/test/java/com/diagramio/e2e`: khởi động cả app trên cổng ngẫu nhiên với PostgreSQL thật và chỉ gọi API qua HTTP, kiểm tra mọi endpoint với từng vai trò (chủ, link edit, link view, người khác, khách). Nhóm này cố ý báo lỗi khi không có Docker để không "xanh giả". Chạy riêng: `./mvnw test -Dtest='com.diagramio.e2e.**'`; bỏ qua: `./mvnw test -Dtest='!com.diagramio.e2e.**'`.
  - Dùng JDK mới hơn 21 (ví dụ 25) thì thêm `-DargLine="-Dnet.bytebuddy.experimental=true"` để Mockito chạy được.
- Xuất lại đặc tả API sau khi đổi endpoint (app đang chạy): `curl -o docs/openapi.yaml http://localhost:8080/v3/api-docs.yaml`. Khóa được sắp xếp cố định và server là URL tương đối, nên file chỉ thay đổi khi API thay đổi; diff khác rỗng nghĩa là phải commit lại file này.
- Thay đổi CSDL: thêm file migration mới dạng `V<số>__mo_ta.sql` (hai dấu gạch dưới) trong `src/main/resources/db/migration`, không sửa các file đã có.

### Link chia sẻ có thời hạn

`POST /api/v1/diagrams/{id}/shares` nhận thêm `expiresAt` dạng ISO-8601 UTC. Bỏ qua hoặc gửi `null` thì link mới hết hạn sau `SHARING_DEFAULT_LINK_TTL` (mặc định `7d`); thời điểm chỉ định phải lớn hơn thời gian hiện tại. Response tạo, liệt kê và đổi quyền trả thêm `expiresAt`.

`GET /api/v1/diagrams/{id}/shares` trả `PageResponse<ShareResponse>` (sắp xếp `created_at DESC, id DESC`), hỗ trợ `status=all|active|expired` (mặc định `all`), `page` (từ `0`), `size` (`1..100`, mặc định `20`). Link cũ `expires_at = NULL` thuộc nhóm `active`.

Migration V4 giữ `expires_at = NULL` cho link cũ: các link này tiếp tục không hết hạn để tránh làm hỏng liên kết đã phát hành. Đổi quyền không gia hạn link. Chủ sở hữu vẫn xem và thu hồi được link hết hạn. Tại `now >= expiresAt`, URL chia sẻ trả 404; header `X-Share-Token` không còn cấp quyền, nhưng quyền độc lập từ JWT hoặc sơ đồ công khai vẫn được giữ.

### Cache đọc một instance

Cache Caffeine nằm ở tầng infrastructure, không cache response hay kết quả quyết định quyền. Mỗi request vẫn kiểm tra quyền. Chỉ cache lần đọc thành công theo ID/token, không cache danh sách hoặc kết quả không tồn tại.

| Biến cấu hình | Mặc định | Ý nghĩa |
|---|---|---|
| `CACHE_MODE` | `disabled` | `local` cho **1 instance**; `redis` để đồng bộ L2 + Pub/Sub invalidation khi chạy **nhiều instance**; `disabled` để tắt |
| `CACHE_DIAGRAM_MAX_WEIGHT_BYTES` | `67108864` | 64 MiB trọng số ước lượng: 512 byte metadata + 2 byte mỗi ký tự JSON/tên, không phải giới hạn toàn bộ JVM heap |
| `CACHE_DIAGRAM_TTL` | `60s` | Thời gian tối đa giữ sơ đồ từ lúc nạp, không kéo dài khi đọc |
| `CACHE_SHARE_MAX_ENTRIES` | `10000` | Số token tối đa trong cache |
| `CACHE_SHARE_TTL` | `30s` | TTL token, luôn bị giới hạn thêm bởi thời gian còn lại của link |
| `REDIS_HOST`, `REDIS_PORT` | `localhost`, `6379` | Địa chỉ Redis dùng khi `CACHE_MODE=redis` |
| `CACHE_REDIS_CHANNEL`, `CACHE_REDIS_KEY_PREFIX` | `diagramio:cache:invalidation:v1`, `diagramio:cache:` | Kênh Pub/Sub invalidation và tiền tố khóa L2 Redis |

Khóa sơ đồ là UUID; token dùng khóa SHA-256 trong cache riêng. Không đưa danh tính người gọi vào khóa, không ghi token ra log. Giá trị sơ đồ được sao chép khi vào/ra cache để sửa thất bại không thay đổi dữ liệu cache; metadata link là bất biến. Dữ liệu token vẫn được kiểm tra hết hạn bằng đồng hồ UTC trên mọi lần sử dụng, kể cả cache hit.

| Thay đổi | Xử lý cache sau commit thành công |
|---|---|
| Sửa nội dung/metadata, công khai/riêng tư, restore | Xóa sơ đồ theo UUID |
| Xóa sơ đồ | Xóa sơ đồ theo UUID và các token thuộc sơ đồ đó; giữ nguyên token của sơ đồ khác |
| Tạo link | Xóa đúng khóa SHA-256 của token vừa lưu, giữ nguyên các token khác |
| Đổi quyền, thu hồi | Xóa đúng entry cache của link theo `shareId`, giữ nguyên các token khác |
| Hết hạn link | Entry tự hết hạn; kiểm tra đồng hồ vẫn chặn quyền nếu entry chưa được dọn |
| Rollback | Không công bố dữ liệu chưa commit, không xóa cache vì thay đổi thất bại |

Các lần đọc trong transaction luôn bỏ qua cache, đặc biệt sau khóa dòng khi lưu/restore phiên bản. Nhiều request miss đồng thời trên cùng một khóa được gom (singleflight) thành một truy vấn CSDL duy nhất và mỗi caller vẫn nhận bản sao `Diagram` độc lập; tác vụ nạp theo dõi invalidation đúng phạm vi (theo khóa sơ đồ, `shareId` hoặc `diagramId`) và thử lại tối đa 1 lần để không nạp dữ liệu cũ mà không gây livelock dưới tải ghi cao. Việc thu hồi/đổi quyền áp dụng từ request tiếp theo sau khi thao tác hoàn tất, không hủy request đã xác thực đang chạy.

**Khi không dùng `redis`, nhiều instance bắt buộc để `CACHE_MODE=disabled` trên tất cả instance** (không dùng `local` cho nhiều instance). Khi bật `CACHE_MODE=redis`, `RedisCacheBackplane` chia sẻ bản chụp qua Redis L2 (không bao giờ lưu `shareToken` thô vào Redis, chỉ lưu khóa SHA-256 + metadata) và đồng bộ xóa L1 liên instance theo phạm vi qua Redis Pub/Sub, đồng thời fail-open về PostgreSQL nếu Redis tạm gián đoạn. Cơ chế bypass transaction, xóa sau commit, xóa cache sau restore trên một instance và hành vi nhiều instance đã được kiểm thử tự động (`MultiInstanceCacheAndSharingE2eTest`, `MultiInstanceRedisCacheE2eTest`) và thực nghiệm qua Nginx.

### Đo đọc lặp với và không có cache

Test `ReadCacheBenchmarkTest` chạy HTTP thật với PostgreSQL Testcontainers, cùng một sơ đồ công khai khoảng 64 KiB JSON, 40 lượt warm-up rồi 200 lượt đo tuần tự cho từng vai trò/đường truy cập. TTL riêng của benchmark là 10 phút để không lẫn cache hết hạn vào phép đo hot-read; cơ chế TTL được kiểm tra riêng bằng unit test. Hibernate đếm toàn bộ prepared SQL statements trong khoảng đo; số SQL được assert, độ trễ chỉ báo cáo để tránh test phụ thuộc tốc độ máy. Cache đã nóng nên kỳ vọng 0 SQL cho các lượt đo, không có nghĩa cold start hoặc workload có ghi cũng không truy vấn.

```bash
./mvnw -q -Dtest=ReadCacheBenchmarkTest -Dcache.mode=disabled test
./mvnw -q -Dtest=ReadCacheBenchmarkTest -Dcache.mode=local test
```

Chạy hai lệnh lần lượt khi máy không chạy tải khác; giữ nguyên TTL và dataset. Các dòng `CACHE_BENCH` in mode, số lượt, số SQL, mean/p50/p95 HTTP theo ms; đây là smoke benchmark cục bộ, không thay thế kiểm thử tải đồng thời ở mục 6.

Kết quả ngày 16/11/2026 trên Windows, JDK 21.0.4, PostgreSQL `15-alpine` qua Docker Desktop; hai mode chạy tuần tự, không chạy test khác song song:

| Kịch bản | SQL/200 lượt, tắt → bật | Mean HTTP ms, tắt → bật | p95 HTTP ms, tắt → bật |
|---|---|---|---|
| Owner qua JWT | 200 → 0 | 13.933 → 6.230 | 16.770 → 8.014 |
| Editor qua header token | 400 → 0 | 15.774 → 4.048 | 19.875 → 5.777 |
| Viewer qua header token | 400 → 0 | 14.446 → 3.152 | 19.027 → 4.218 |
| Anonymous xem công khai | 200 → 0 | 9.141 → 2.873 | 12.732 → 4.062 |
| URL chia sẻ | 400 → 0 | 12.384 → 3.213 | 15.140 → 4.359 |

Trong 1.000 lượt hot-read, SQL giảm từ 1.600 xuống 0 (100%); mean giảm khoảng 55–78%, p95 giảm khoảng 52–78%. Đây là số đo quan sát của một lượt so sánh, gồm chi phí HTTP/serialize và mạng Docker cục bộ, không phải cam kết độ trễ production.

Kiểm tra một instance: `ReadCacheTest`, `ReadCacheAdaptersTest`, `ReadCacheE2eTest` (với `-Dcache.mode=local`), `RestoreAtomicityIntegrationTest` và `ShareExpiryMigrationTest` xác nhận owner/editor/viewer/anonymous, hết hạn đúng ranh giới thời gian, giữ link cũ `expires_at = NULL` khi nâng V3 → V4, đổi quyền/thu hồi, chuyển riêng tư, restore, xóa cascade, rollback và race khi nạp lại cache.

### Kiểm chứng cache và chia sẻ trên nhiều instance

- **Test tự động hai instance (`MultiInstanceCacheAndSharingE2eTest`):** khởi chạy hai instance Spring Boot độc lập nối chung một PostgreSQL Testcontainer:
  - Khi `CACHE_MODE=disabled` trên cả hai instance: thao tác sửa nội dung, restore qua `X-Share-Token`, chuyển công khai/riêng tư, đổi quyền link (`edit` ↔ `view`), thu hồi link, hết hạn link, link cũ không thời hạn (`expires_at = NULL`) và xóa sơ đồ trên instance A được instance B phản ánh ngay ở request kế tiếp.
  - Khi bật `CACHE_MODE=local` trên cả hai instance: xác nhận instance B vẫn trả dữ liệu cũ và token đã thu hồi từ cache cục bộ của chính nó cho tới hết TTL, chứng minh bắt buộc phải để `CACHE_MODE=disabled` khi chưa có đồng bộ invalidation liên instance.
- **Thực nghiệm cụm Compose + Nginx (`deploy/multi-instance/compose.yml`):** ngày 30/11/2026 dựng đầy đủ `postgres`, `backend1`, `backend2` (`CACHE_MODE=disabled`) và `nginx` trên cổng `127.0.0.1:8088`, chạy kiểm thử HTTP qua load balancer. Log Nginx xác nhận request luân phiên qua cả hai upstream (`172.22.0.3:8080` và `172.22.0.4:8080`), `shareUrl` giữ đúng host/port qua `X-Forwarded-*`, `/actuator/prometheus` bị chặn `404` tại Nginx, và toàn bộ luồng restore, đổi quyền, thu hồi, chuyển riêng tư, xóa sơ đồ nhất quán giữa hai backend.

### Offload lưu trữ qua Valet Key (MinIO), ACL và Cache Redis nhiều instance

- **Anti-Corruption Layer (ACL):** Tầng `domain` giữ thuần Java qua các port `ExportRenderer`, `ExportStorage`, `DiagramObjectStorage`, `ExportJobRepository`; tầng `infrastructure` bọc render `JSON`/`SVG`/`PNG` (thuần Java, không phụ thuộc native `java.awt`/X11) và MinIO SDK (`MinioExportStorageAdapter` với client nội bộ + client ký URL công khai).
- **Valet Key (Pre-signed URL GET):**
  - `GET /api/v1/diagrams/{id}/download-url?format=json|svg|png`: kiểm tra quyền qua `DiagramAccess` rồi cấp Pre-signed URL ngắn hạn (mặc định `60s`, tối đa `300s`, chỉ cho phép `GET`) để client tải trực tiếp từ MinIO.
  - `GET /api/v1/exports/{jobId}`: tra trạng thái job và cấp Pre-signed URL khi job `COMPLETED` (không lộ `objectKey`), tái kiểm tra quyền xem sơ đồ hiện tại trên mọi lượt gọi.
  - Bật bằng `STORAGE_MINIO_ENABLED=true`, `STORAGE_MINIO_ENDPOINT`, `STORAGE_MINIO_PUBLIC_ENDPOINT`, `STORAGE_MINIO_ACCESS_KEY`, `STORAGE_MINIO_SECRET_KEY`, `STORAGE_MINIO_BUCKET`, `STORAGE_MINIO_PRESIGN_TTL`. Đã cấu hình sẵn dịch vụ `minio` và `redis`/`redis-cache` trong `docker-compose.yml` và `deploy/multi-instance/compose.yml`.
- **Thực nghiệm 3 (`Experiment3ValetKeyAndRedisBenchmarkTest`):** đo trực tiếp trên `postgres:15-alpine`, `redis:7.4-alpine`, `cgr.dev/chainguard/minio:latest` (chi tiết tại [docs/bao-cao-thuc-nghiem-3-valet-key-cache.md](docs/bao-cao-thuc-nghiem-3-valet-key-cache.md)):
  - Tải sơ đồ ~1,9 MB (40 mẫu tuần tự & 10 luồng đồng thời): băng thông qua Spring Boot giảm từ `75.997.080 B` xuống `28.234 B` (**offload 99,963%** sang MinIO).
  - Cache nhiều instance (`disabled` → `redis`, 100 lượt đọc luân phiên + 3 lượt ghi): SQL giảm từ `143` xuống `9` (**-93,71%**), hit-rate tổng L1+L2 đạt **97,81%**, thông lượng tăng từ `132,67` lên `256,96 req/s` (**+93,68%**), độ trễ mean giảm từ `7,086 ms` xuống `3,317 ms`.

### Truy vấn danh sách và index — phần Quân

Danh sách cá nhân/công khai trả metadata và tổng số bằng **một SQL** dùng CTE `NOT MATERIALIZED`; trang rỗng vẫn trả đúng tổng số. Thứ tự là `updated_at DESC, id DESC`, không tải cột JSON `data`. Tìm kiếm coi `%`, `_` và `!` trong tên là ký tự thông thường.

Migration `V6__optimize_diagram_listing.sql` bổ sung index `(owner_id, updated_at DESC, id DESC)`, `(owner_id, diagram_type, updated_at DESC, id DESC)`, index riêng cho sơ đồ công khai, GIN `pg_trgm` trên `UPPER(title)` và index `diagram_shares.diagram_id`. Index owner đơn cũ được thay bằng index có cùng tiền tố. V4 thời hạn chia sẻ và V5 token family giữ nguyên; V6 không đổi dữ liệu hoặc hợp đồng API.

Chạy lại phép đo bằng JDK 21 từ thư mục repository:

```powershell
./scripts/performance/Run-DiagramListingBenchmark.ps1 -Java 'C:/Program Files/Java/jdk-21/bin/java.exe'
```

Mặc định script tạo PostgreSQL 16.4 cục bộ trên `127.0.0.1:55433`, dùng database tạm có tên ngẫu nhiên rồi xóa database đó và dừng server sau khi chạy. Có thể cung cấp `-JdbcUrl`, `-DbUser`, `-DbPassword`, `-PostgresJdbcJar` để dùng một server khác; tài khoản cần quyền tạo database. Script không ghi dữ liệu vào database được chỉ định trong URL.

Kết quả và phương pháp đo nằm trong [docs/performance](docs/performance): CSV tổng hợp, mẫu đo từng lượt, môi trường và `EXPLAIN (ANALYZE, BUFFERS, SETTINGS)`. Benchmark đọc trực tiếp mẫu SQL hiện tại trong `DiagramRepositoryAdapter`, kiểm tra ID/tổng số trả về, so sánh baseline cũ, truy vấn hiện tại trước index và sau V6. Đây là phép đo JDBC tuần tự với cache đã nóng, không bao gồm HTTP hoặc thời gian lấy connection; không dùng số này thay cho thông lượng tải đồng thời của hệ thống.

Số đo ngày 30/11/2026 trên PostgreSQL 16.4, JDK 21.0.8, 100.000 sơ đồ và 100.000 link, 10 lượt warm-up rồi 30 mẫu mỗi kịch bản. Bảng dưới so sánh **cùng truy vấn production 1 SQL**, trước V6 → sau V6:

| Kịch bản | Median ms, trước → sau | p95 ms, trước → sau |
|---|---|---|
| Danh sách cá nhân | 7.084 → 1.456 | 8.110 → 1.573 |
| Cá nhân, lọc loại | 6.523 → 1.220 | 7.216 → 1.353 |
| Cá nhân, tìm tên | 5.796 → 1.396 | 6.201 → 1.587 |
| Danh sách công khai | 13.201 → 0.789 | 14.206 → 1.021 |
| Cá nhân, offset 10.000 | 8.598 → 2.617 | 9.932 → 2.892 |
| Cá nhân, offset vượt dữ liệu | 8.173 → 8.411 | 9.450 → 9.447 |
| Link theo diagram_id | 3.906 → 0.250 | 4.359 → 0.450 |

EXPLAIN xác nhận truy vấn tìm tên dùng GIN `idx_diagrams_title_upper_trgm`; tra link chuyển từ sequential scan sang bitmap index scan trên `idx_diagram_shares_diagram_id`. Trang vượt dữ liệu vẫn phải đi qua offset nên không cải thiện median trong lần đo này. CSV lưu đủ các kịch bản, kể cả không có kết quả; baseline cũ được dựng lại riêng và không bảo đảm thứ tự. Đây là kết quả một lần chạy, chưa phải cam kết hiệu năng production.

Kiểm tra riêng phần danh sách và nâng schema:

```bash
./mvnw -Dtest=DiagramListingMigrationTest,DiagramPaginationIntegrationTest,DiagramControllerTest,DiagramServiceTest,DiagramE2eTest,ArchitectureTest test
```

Các test database phải thực sự chạy trên PostgreSQL; kiểm tra báo cáo Surefire để tránh coi test bị skip là đạt. `DiagramListingMigrationTest` kiểm tra nâng V5 lên V6 giữ nguyên sơ đồ, link cũ/mới, snapshot, token family, checksum Flyway và xóa cascade.

Kiểm chứng ngày 30/11/2026: các suite ở lệnh trên đều đạt trên JDK 21 và PostgreSQL thật. Toàn bộ `mvn test` chạy 636 test, 633 đạt, 3 thất bại, không có lỗi thực thi hoặc test bị bỏ qua. Ba thất bại auth/cache đã được tái hiện trên main `88fed65` trước thay đổi này; chi tiết trong [validation.txt](docs/performance/validation.txt).

## 6. Kiểm thử tải trên Kaggle

Link notebook: https://www.kaggle.com/code/minhwayne/diagramio

Toàn bộ hệ thống gồm ứng dụng Spring Boot (Java 21), CSDL PostgreSQL 16 và công cụ Locust (headless) được khởi chạy trực tiếp trên cùng một Kaggle Notebook (`localhost:8080`). Việc kiểm thử trên `localhost` giúp loại bỏ hoàn toàn độ trễ đường truyền Internet và đo lường chính xác hiệu năng thực tế của Backend. Kết quả dưới đây là mốc baseline; pha 2 cần chạy lại cùng cấu hình và kịch bản để so sánh.

| Thông số             | Giá trị                                                                                                                                                                                                                                                                    |
| ---------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Máy                   | Kaggle Notebook CPU: 4 vCPU, 31 GB RAM                                                                                                                                                                                                                                       |
| Phần mềm             | Java 21, PostgreSQL 16, Locust (Python 3.13)                                                                                                                                                                                                                                 |
| Mã nguồn được đo | commit `ca41f27` (trước khi merge PR #14)                                                                                                                                                                                                                                |
| Dữ liệu ban đầu    | Pre-seed sẵn 100 tài khoản cố định vào CSDL trước khi đo                                                                                                                                                                                                           |
| Kịch bản             | Mỗi Virtual User đăng nhập 1 lần duy nhất lúc khởi tạo (`on_start`), sau đó chạy lặp liên tục chuỗi 5 bước nghiệp vụ (Tạo sơ đồ → Sửa & Snapshot → Khôi phục → Tạo link chia sẻ → Truy cập link chia sẻ) cho đến hết thời gian đo. |

### Cách chạy trên Kaggle Notebook:

1. Cài đặt JDK 21, PostgreSQL 16 và Locust (`pip install locust`).
2. Chuyển cơ chế xác thực PostgreSQL sang `trust` cho `localhost` và tạo database `diagramio`.
3. Clone repository, build ứng dụng bằng `./mvnw clean package -DskipTests` và chạy `java -jar target/diagramio-0.0.1-SNAPSHOT.jar &` (Flyway tự động tạo bảng).
4. Khởi tạo dữ liệu mẫu (Pre-seed 100 users) và thực thi script Locust đo tải ở các mức 10, 50, 100 users.

---

### Kết quả kiểm thử chi tiết theo từng mức tải

#### Mức tải 10 Users (Tải nhẹ)

* **Tổng RPS:** 329.78 requests/s | **Tổng Tỉ lệ lỗi:** 0.0% | **p95 Tổng:** 7 ms | **p99 Tổng:** 9 ms

| Phương thức & Endpoint                                | RPS   | p95 (ms) | p99 (ms) | Tỉ lệ lỗi |
| -------------------------------------------------------- | ----- | -------- | -------- | ------------ |
| POST /api/v1/auth/login *(on_start)*                   | 0.06  | 320      | 320      | 0.0%         |
| POST /api/v1/diagrams                                    | 54.98 | 6        | 8        | 0.0%         |
| PUT /api/v1/diagrams/[id]                                | 54.97 | 7        | 9        | 0.0%         |
| POST /api/v1/diagrams/[id]/versions                      | 54.97 | 7        | 9        | 0.0%         |
| POST /api/v1/diagrams/[id]/versions/[version_id]/restore | 54.95 | 8        | 10       | 0.0%         |
| POST /api/v1/diagrams/[id]/shares                        | 54.93 | 7        | 9        | 0.0%         |
| GET /api/v1/shares/[token]                               | 54.93 | 5        | 6        | 0.0%         |

---

#### Mức tải 50 Users (Tải trung bình)

* **Tổng RPS:** 736.22 requests/s | **Tổng Tỉ lệ lỗi:** 0.0% | **p95 Tổng:** 46 ms | **p99 Tổng:** 56 ms

| Phương thức & Endpoint                                | RPS    | p95 (ms) | p99 (ms) | Tỉ lệ lỗi |
| -------------------------------------------------------- | ------ | -------- | -------- | ------------ |
| POST /api/v1/auth/login *(on_start)*                   | 0.28   | 490      | 500      | 0.0%         |
| POST /api/v1/diagrams                                    | 122.78 | 46       | 56       | 0.0%         |
| PUT /api/v1/diagrams/[id]                                | 122.72 | 47       | 57       | 0.0%         |
| POST /api/v1/diagrams/[id]/versions                      | 122.70 | 40       | 50       | 0.0%         |
| POST /api/v1/diagrams/[id]/versions/[version_id]/restore | 122.64 | 46       | 58       | 0.0%         |
| POST /api/v1/diagrams/[id]/shares                        | 122.58 | 46       | 58       | 0.0%         |
| GET /api/v1/shares/[token]                               | 122.53 | 44       | 53       | 0.0%         |

---

#### Mức tải 100 Users (Tải cao)

* **Tổng RPS:** 747.49 requests/s | **Tổng Tỉ lệ lỗi:** 0.0% | **p95 Tổng:** 110 ms | **p99 Tổng:** 130 ms

| Phương thức & Endpoint                                | RPS    | p95 (ms) | p99 (ms) | Tỉ lệ lỗi |
| -------------------------------------------------------- | ------ | -------- | -------- | ------------ |
| POST /api/v1/auth/login *(on_start)*                   | 0.56   | 590      | 660      | 0.0%         |
| POST /api/v1/diagrams                                    | 124.68 | 110      | 130      | 0.0%         |
| PUT /api/v1/diagrams/[id]                                | 124.59 | 110      | 130      | 0.0%         |
| POST /api/v1/diagrams/[id]/versions                      | 124.54 | 100      | 120      | 0.0%         |
| POST /api/v1/diagrams/[id]/versions/[version_id]/restore | 124.48 | 110      | 130      | 0.0%         |
| POST /api/v1/diagrams/[id]/shares                        | 124.38 | 110      | 130      | 0.0%         |
| GET /api/v1/shares/[token]                               | 124.26 | 110      | 120      | 0.0%         |

---

### Nhận xét & Đánh giá hiệu năng Baseline

1. **Thông lượng tối đa (Maximum Throughput):** Sau khi giải phóng được điểm nghẽn BCrypt login lặp lại, thông lượng hệ thống đạt mốc ngưỡng giới hạn ~747 - 750 RPS trên cấu hình 4 vCPU của Kaggle.
2. **Độ trễ:**
   * Ở mức 10 users: Độ trễ phản hồi thấp, p95 chỉ từ 5ms – 8ms.
   * Ở mức 50 users: Độ trễ giữ ổn định ở mốc 40ms – 47ms.
   * Ở mức 100 users: Tổng RPS bắt đầu chạm trần bão hòa (~747 req/s), độ trễ p95 tăng lên 100ms – 110ms nhưng hệ thống vẫn phản hồi dưới 0.15s.
3. **Độ tin cậy:** Tỉ lệ lỗi ghi nhận 0.0% trên toàn bộ 3 mức tải, khẳng định tính toàn vẹn dữ liệu và khả năng quản lý connection pool của Spring Boot + PostgreSQL vận hành rất chính xác.

## 7. Hướng cải tiến cho pha 2

Baseline cố ý chưa tối ưu. Các hướng dưới đây đều đo được trước và sau bằng cùng kịch bản ở mục 6.

| Thuộc tính | Hiện trạng | Hướng cải tiến |
|---|---|---|
| Hiệu năng truy vấn | V6 đã có index tổng hợp theo owner/loại/thứ tự, index public, GIN `pg_trgm` cho tên và index `diagram_shares.diagram_id`; số đo và EXPLAIN nằm trong `docs/performance` | Theo dõi kế hoạch truy vấn và chi phí ghi khi dữ liệu tăng; chọn thêm index theo số đo |
| Hiệu năng danh sách | Danh sách cá nhân và công khai chỉ đọc 9 cột metadata, không đọc `data`; một SQL trả cả danh sách và tổng số, kể cả khi trang rỗng. Kết quả được ánh xạ sang `DiagramSummary`, sắp xếp `updated_at DESC, id DESC` | Đo hiệu năng trên dữ liệu thực; cân nhắc phân trang theo con trỏ khi offset lớn |
| Hiệu năng đọc | Có cache Caffeine opt-in cho sơ đồ và token trên một instance; mặc định tắt | Đo workload thực tế; bổ sung đồng bộ invalidation và kiểm thử khi chạy nhiều instance trước khi bật cache phân tán |
| Dung lượng dữ liệu | Mỗi lần sửa gửi lại toàn bộ `data`; mỗi phiên bản lưu nguyên một bản sao `data` | Nén response bằng gzip; chỉ gửi phần thay đổi (JSON Patch); lưu phiên bản dạng phần khác biệt hoặc nén |
| Khả năng mở rộng | Chạy một bản app. App không giữ trạng thái phiên (JWT), khóa và `version` nằm trong CSDL | Chạy nhiều bản app sau load balancer (ví dụ `docker compose up --scale app=3` cùng nginx); khi CSDL thành nút thắt thì thêm bản sao chỉ đọc và chỉnh pool kết nối |
| Cộng tác thời gian thực | Hai người cùng sửa thì người lưu sau nhận 409 và phải tải lại sơ đồ | Dùng CRDT (ví dụ Yjs hoặc Automerge) qua WebSocket để các thay đổi tự gộp mà không mất dữ liệu; cấp danh tính khách cho từng người mở link để biết ai đang sửa; khi chạy nhiều bản app cần kênh đồng bộ chung giữa các bản (ví dụ Redis pub/sub) |
| Bảo mật | Link mới có hạn dùng, link cũ không hết hạn; đã có rate limit xác thực (in-memory), phát hiện tái sử dụng refresh token, cấu hình CORS và kiểm tra secret profile `prod` | Cân nhắc thời gian chuyển tiếp cho link cũ; đồng bộ rate limit nhiều instance (ví dụ Redis) |
| Đo lường | Đã tích hợp Spring Boot Actuator và Prometheus metrics (thời gian phản hồi, tỉ lệ lỗi, HikariCP) | Theo dõi metrics và tối ưu thêm theo kết quả kiểm thử tải |

## 8. Tài liệu liên quan

- [docs/openapi.yaml](docs/openapi.yaml): đặc tả API dạng OpenAPI 3.1. Xem trực quan bằng cách mở file trong [Swagger Editor](https://editor.swagger.io) (File, Import file) hoặc extension OpenAPI của VS Code.
- [docs/luong-nghiep-vu.md](docs/luong-nghiep-vu.md): flowchart các luồng xác thực, phân quyền, cập nhật sơ đồ, phiên bản và chia sẻ.
- [docs/huong-dan-giam-sat-metrics.md](docs/huong-dan-giam-sat-metrics.md): hướng dẫn giám sát hệ thống với Prometheus Metrics & Spring Boot Actuator (thời gian phản hồi, tỷ lệ lỗi, connection pool HikariCP).
- [docs/bao-cao-cursor-pagination.md](docs/bao-cao-cursor-pagination.md): báo cáo đo hiệu năng và `EXPLAIN ANALYZE` so sánh Offset + `count(*)` với Keyset Cursor pagination, dữ liệu đo tại [docs/performance/cursor](docs/performance/cursor).
- [docs/bao-cao-thuc-nghiem-3-valet-key-cache.md](docs/bao-cao-thuc-nghiem-3-valet-key-cache.md): báo cáo Thực nghiệm 3 về ACL, Valet Key (MinIO) và đồng bộ Redis `ReadCache` nhiều instance, dữ liệu đo tại [docs/performance/experiment3](docs/performance/experiment3).

### Restore với kiểm tra version client

POST `/api/v1/diagrams/{id}/versions/{version_id}/restore` bắt buộc body `{"expectedVersion":5}`. Lấy version từ GET diagram; không dùng số thứ tự snapshot. Body thiếu hoặc version không hợp lệ trả 400. Version lệch trả 409 và không tạo backup hay đổi sơ đồ; tải lại và xác nhận ý định trước khi thử lại.

### Giới hạn body HTTP

Backend giới hạn tổng body mặc định 8 MiB qua `APP_HTTP_MAX_REQUEST_BODY_SIZE=8MB`, vượt trả 413; data sơ đồ vẫn tối đa 2 MiB và quá ngưỡng trả 400. Giới hạn tổng body được kiểm tra trước controller, kể cả request chunked; mặc định tương ứng Nginx `client_max_body_size 8m`.
