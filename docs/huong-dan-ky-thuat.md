# DiagramIO · Hướng dẫn kỹ thuật

[Tổng hợp cải tiến và kiểm tải](../README.md) · [Đặc tả OpenAPI](openapi.yaml) · [Triển khai nhiều instance](../deploy/multi-instance/compose.yml)

Các lệnh dưới đây chạy từ thư mục gốc của dự án. Các số đo cục bộ được giữ theo ngày và phiên bản để tra cứu khi chạy lại từng thử nghiệm.

## 1. Bài toán và phạm vi

Ứng dụng hỗ trợ hai nhóm người dùng lưu và chia sẻ sơ đồ UML, ERD.

- **Khách** xem sơ đồ công khai hoặc dùng liên kết để xem hay sửa tùy quyền được cấp.
- **Người dùng đã đăng nhập** có thể tạo, sửa, xóa sơ đồ của mình, lưu và khôi phục phiên bản, quản lý liên kết và yêu cầu xuất tệp khi có quyền xem.

Bốn đối tượng chính là User (tài khoản), Diagram (tên, loại UML/ERD, dữ liệu JSON gồm `nodes` và `edges`, trạng thái công khai, chủ sở hữu, `version`), Diagram Version (bản chụp cố định của dữ liệu sơ đồ kèm ghi chú) và Diagram Share (link chia sẻ bằng token với quyền `view` hoặc `edit`).

Pha 1 cung cấp đăng ký, đăng nhập bằng JWT, quản lý sơ đồ, lịch sử phiên bản, khôi phục, chia sẻ công khai hoặc qua liên kết và chống ghi đè bằng optimistic locking.

Pha 2 bổ sung phân trang, cache, tách đọc và ghi, xuất JSON/SVG/PNG, kiểm soát tải và giám sát. Phạm vi backend chưa bao gồm canvas, cộng tác thời gian thực, OAuth, khôi phục mật khẩu qua email hay xuất PDF.

## 2. Công nghệ

| Thành phần | Lựa chọn |
| --- | --- |
| Ngôn ngữ, framework | Java 21, Spring Boot 3.4 (Web, Validation, Security) |
| CSDL | PostgreSQL 15 trong Compose, Spring Data JPA, Flyway quản lý schema |
| Xác thực | JWT (jjwt), BCrypt, refresh token lưu dạng SHA-256 |
| Tài liệu API | springdoc-openapi (Swagger UI) |
| Đóng gói | Docker, Docker Compose |
| Dịch vụ hỗ trợ | Nginx, Caffeine, Redis, MinIO, Resilience4j, Prometheus và Grafana |
| Kiểm thử | JUnit 5, Mockito, MockMvc, Testcontainers, ArchUnit |

## 3. Kiến trúc

Ứng dụng chia thành ba tầng. Tầng API và tầng truy cập dữ liệu đều phụ thuộc vào tầng nghiệp vụ. Tầng nghiệp vụ chỉ dùng Java thuần.

| Tầng | Package | Vai trò | Được dùng |
| --- | --- | --- | --- |
| API | `api` | Controller, DTO, kiểm tra đầu vào, `GlobalExceptionHandler` đổi ngoại lệ nghiệp vụ thành mã HTTP | Spring Web |
| Nghiệp vụ | `domain` | Model, service, interface repository, ngoại lệ nghiệp vụ, luật phân quyền | Chỉ Java thuần |
| Truy cập dữ liệu | `infrastructure` | Entity JPA, Spring Data repository, adapter cài đặt interface của domain, BCrypt, JWT, filter xác thực | Spring Data JPA, Spring Security |
| Lắp ghép | `config` | Tạo service của domain bằng `@Bean`, cấu hình bảo mật và OpenAPI | Spring |

Tầng nghiệp vụ không import Spring, JPA hay Servlet (không có `@Service`, `@Entity`, `@Transactional`). Quy tắc này được `ArchitectureTest` (ArchUnit) kiểm tra mỗi lần chạy test.

### Cấu trúc mã nguồn

```
src/main/java/com/diagramio/
├── api/              Controller, DTO, xử lý lỗi và xác thực người gọi
├── domain/           auth, user, diagram, version, share, access, export, security, exception
├── infrastructure/   Adapter PostgreSQL, cache, hàng đợi, bảo mật và lưu trữ đối tượng
└── config/           Cấu hình và khởi tạo bean
src/main/resources/db/migration/   Flyway V1–V9
```

### Quy tắc thiết kế

- Hai filter xác thực xử lý `Authorization: Bearer <token>` và `X-Share-Token` trước khi yêu cầu tới controller.
- Thông tin người gọi được gom vào `Caller` (người dùng đăng nhập và/hoặc link chia sẻ). Các điều kiện về quyền nằm trong `Caller` với bốn hàm `canView`, `canViewHistory`, `canEdit`, `canManage`, nên service không cần biết người gọi đến bằng cách nào. Controller không tự đọc thông tin xác thực mà nhận sẵn tham số `Caller` (khách nếu không đăng nhập, không có link) hoặc `@CurrentUser UUID` (endpoint cần tài khoản, thiếu thì 401).
- Transaction được truyền vào domain qua interface `TransactionRunner`. Tầng infrastructure cài đặt bằng `TransactionTemplate`. Nhờ vậy service vẫn là Java thuần mà vẫn bọc được nhiều bước trong một transaction (làm mới token, lưu và khôi phục phiên bản). Khi nào cần transaction được ghi thành quy tắc trong `AGENTS.md`.
- Service kiểm tra quyền qua `DiagramAccess.require(id, caller, Permission)` để trả 404, 401 hoặc 403 thống nhất cho mọi module.
- Dữ liệu sơ đồ là kiểu `DiagramData` (kiểm tra cấu trúc và 2 MiB khi tạo từ request), loại sơ đồ là enum `DiagramType`. `Diagram` tách metadata (`updateMetadata`) khỏi nội dung (`replaceContent`). Mọi thay đổi nội dung, kể cả khôi phục phiên bản, đi qua `replaceContent`.
- Chống ghi đè khi nhiều người cùng sửa bằng optimistic locking (`@Version`). Lưu và khôi phục phiên bản khóa dòng sơ đồ (`SELECT ... FOR UPDATE`) để các yêu cầu đồng thời xếp hàng.
- Flyway quản lý schema, Hibernate kiểm tra bằng `ddl-auto: validate`. Ngoài các bảng nghiệp vụ ban đầu, các [migration](../src/main/resources/db/migration) bổ sung giới hạn đăng nhập, bảng `diagram_index` và các bảng phục vụ xuất tệp.

## 4. Đặc tả API

Mọi endpoint có tiền tố `/api/v1`. Đặc tả đầy đủ (request, response, mã lỗi) nằm trong [docs/openapi.yaml](openapi.yaml). Khi app đang chạy có thể xem và gọi thử trên Swagger UI tại `http://localhost:8080/swagger-ui.html`. Các luồng xử lý phức tạp được vẽ trong [docs/luong-nghiep-vu.md](luong-nghiep-vu.md).

| Nhóm | Method | Endpoint | Mô tả | Quyền |
| --- | --- | --- | --- | --- |
| Xác thực | POST | `/auth/register` | Đăng ký tài khoản | Công khai |
| | POST | `/auth/login` | Đăng nhập, nhận access token và refresh token | Công khai |
| | POST | `/auth/refresh-token` | Đổi refresh token lấy cặp token mới | Công khai |
| | POST | `/auth/logout` | Thu hồi refresh token | Đăng nhập |
| | GET | `/users/me` | Thông tin cá nhân | Đăng nhập |
| | PATCH | `/users/me/password` | Đổi mật khẩu và thu hồi toàn bộ refresh token, cần mật khẩu cũ | Đăng nhập |
| Sơ đồ | GET | `/diagrams` | Lọc sơ đồ của tôi theo loại, tên và phân trang | Đăng nhập |
| | POST | `/diagrams` | Tạo sơ đồ mới | Đăng nhập |
| | GET | `/diagrams/public` | Danh sách sơ đồ công khai | Công khai |
| | GET | `/diagrams/{id}` | Chi tiết sơ đồ kèm dữ liệu | Sơ đồ công khai, chủ, hoặc có link |
| | PUT | `/diagrams/{id}` | Cập nhật sơ đồ, kèm `version` | Chủ hoặc link edit |
| | DELETE | `/diagrams/{id}` | Xóa sơ đồ | Chủ |
| Phiên bản | GET | `/diagrams/{id}/versions` | Lịch sử theo trang, mới nhất trước (`page`, `size`) | Chủ hoặc có link |
| | POST | `/diagrams/{id}/versions` | Lưu phiên bản mới kèm ghi chú | Chủ hoặc link edit |
| | GET | `/diagrams/{id}/versions/{version_id}` | Chi tiết một phiên bản | Chủ hoặc có link |
| | POST | `/diagrams/{id}/versions/{version_id}/restore` | Khôi phục với `expectedVersion` | Chủ hoặc link edit |
| Chia sẻ | GET | `/diagrams/{id}/shares` | Danh sách link chia sẻ | Chủ |
| | POST | `/diagrams/{id}/shares` | Tạo link quyền `view` hoặc `edit` | Chủ |
| | PATCH | `/diagrams/{id}/shares/{share_id}` | Đổi quyền của link | Chủ |
| | DELETE | `/diagrams/{id}/shares/{share_id}` | Thu hồi link | Chủ |
| | GET | `/shares/{token}` | Mở liên kết để xem sơ đồ và quyền được cấp | Liên kết còn hiệu lực |
| Xuất tệp | POST | `/diagrams/{id}/exports` | Nhận yêu cầu xuất JSON, SVG hoặc PNG (`202`) | Đăng nhập và có quyền xem |
| | GET | `/exports/{jobId}` | Trạng thái và URL tải khi hoàn tất | Có quyền xem sơ đồ |
| | GET | `/diagrams/{id}/download-url` | Cấp URL tải trực tiếp theo `format` | Có quyền xem sơ đồ |
| Hệ thống | GET | `/health` | Trạng thái dịch vụ và các phụ thuộc | Công khai |

Người dùng đăng nhập gửi `Authorization: Bearer <accessToken>`. Người nhận liên kết gửi `X-Share-Token: <shareToken>` trên các đường dẫn hỗ trợ quyền qua liên kết. Nếu gửi cả hai, hệ thống gộp quyền tương ứng. Tạo tác vụ xuất tệp vẫn yêu cầu tài khoản.

### Quy tắc nghiệp vụ

- Mật khẩu băm bằng BCrypt. Access token có hạn 15 phút. Refresh token có hạn 7 ngày, chỉ dùng được một lần và DB chỉ lưu bản băm. Sai email hay sai mật khẩu đều trả cùng một thông báo.
- Sơ đồ mới luôn ở chế độ riêng tư, dữ liệu khởi tạo là `{"nodes": [], "edges": []}`, loại chỉ nhận `UML` hoặc `ERD`.
- Khi cập nhật, client gửi `version` đang thấy. Lệch với CSDL thì trả 409 và dữ liệu giữ nguyên. Khớp thì `version` tăng thêm 1. Trường `data` phải là object có mảng `nodes` và `edges`, tối đa 2 MiB. Chỉ chủ được đổi `isPublic`.
- Phiên bản đã lưu không sửa được. Khi khôi phục, hệ thống tự lưu một phiên bản sao lưu trạng thái hiện tại rồi mới chép dữ liệu cũ vào, cả hai bước trong một transaction.
- Chỉ chủ quản lý được link chia sẻ. Link `view` cho xem sơ đồ và lịch sử. Link `edit` cho sửa thêm sơ đồ, lưu và khôi phục phiên bản. Khi thu hồi, liên kết mất hiệu lực tại CSDL. Giữa các instance có thể có độ trễ đồng bộ cache.

### Khôi phục theo phiên bản người dùng đang xem

Khi gọi `POST /api/v1/diagrams/{id}/versions/{version_id}/restore`, gửi `expectedVersion` trong JSON, ví dụ `{"expectedVersion":5}`. Giá trị này lấy từ `version` của sơ đồ hiện tại. `version_id` trên đường dẫn xác định bản chụp cần khôi phục. Thiếu dữ liệu hoặc phiên bản không hợp lệ trả 400. Phiên bản lệch trả 409 và giữ nguyên sơ đồ cùng lịch sử. Hãy đọc lại sơ đồ và xác nhận trước khi thử lại.

### Giới hạn kích thước yêu cầu HTTP

Backend kiểm tra tổng dung lượng trước khi gọi controller, kể cả khi truyền theo từng khối. Mặc định `APP_HTTP_MAX_REQUEST_BODY_SIZE=8MB` tương ứng với `client_max_body_size 8m` ở Nginx. Vượt 8 MiB trả 413. Riêng trường `data` vượt 2 MiB trả 400.

### Thu hồi refresh token khi đổi mật khẩu

`PATCH /api/v1/users/me/password` vẫn nhận `currentPassword`, `newPassword` và trả `204` khi thành công. Trong cùng một transaction, hệ thống lưu password hash mới và đánh dấu thu hồi mọi refresh token còn hoạt động của tài khoản, trên tất cả phiên đăng nhập và token family. Refresh token cũ, bao gồm token mới nhất sau rotation, trả `401` khi gọi `/api/v1/auth/refresh-token`. Người dùng có thể đăng nhập bằng mật khẩu mới để nhận cặp token mới. Refresh token của tài khoản khác không bị ảnh hưởng.

Nếu mật khẩu cũ sai hoặc request không hợp lệ, mật khẩu và refresh token được giữ nguyên. Nếu lưu mật khẩu hoặc thu hồi token gặp lỗi, transaction rollback cả hai thay đổi. Access JWT đã cấp vẫn có hiệu lực đến khi hết hạn. Đổi mật khẩu không vô hiệu hóa ngay access token đang có.

Đăng nhập, refresh và đổi mật khẩu đồng bộ bằng khóa dòng người dùng. Refresh lấy khóa người dùng trước khóa token. Nhờ đó, token được cấp bởi thao tác chạy trước lần đổi mật khẩu sẽ bị thu hồi, còn thao tác chạy sau phải dùng trạng thái xác thực mới. Hệ thống dùng lại bảng `refresh_tokens` với cột `revoked`, `revoked_at` và index `idx_refresh_tokens_user` trên `user_id`.

Để kiểm thử chức năng này trên JDK 21, bật Docker cho PostgreSQL và các ca E2E rồi chạy lệnh sau.

```shell
./mvnw "-Dtest=UserServiceTest,AuthServiceTest,UserControllerTest,AuthControllerTest,PasswordChangeIntegrationTest,UserE2eTest,ArchitectureTest" test
```

`PasswordChangeIntegrationTest` kiểm tra thu hồi nhiều phiên, giữ nguyên token người khác, rollback khi lỗi, API thành công/thất bại và tranh chấp với login/refresh. Có thể cấp PostgreSQL riêng cho test này qua `-Ddiagramio.test.jdbc-url`, `-Ddiagramio.test.jdbc-username`, `-Ddiagramio.test.jdbc-password`. Test dùng schema ngẫu nhiên rồi xóa schema đó khi kết thúc. Bộ E2E vẫn cần Docker.

### Phản hồi lỗi

Backend trả thông tin xung đột phiên bản theo mẫu sau.

```json
{ "timestamp": "2026-10-28T07:30:00Z", "status": 409, "error": "Conflict",
  "message": "Diagram version conflict: requested 1, current 2", "path": "/api/v1/diagrams/..." }
```

| Mã | Khi nào |
| --- | --- |
| 400 | Thiếu trường, sai định dạng, `title` dài hơn 255 ký tự, `data` sai cấu trúc hoặc quá 2 MiB, `size` lớn hơn 100, mật khẩu cũ sai |
| 401 | Chưa xác thực, token sai hoặc hết hạn, sai email hoặc mật khẩu. Chỉ cầm `X-Share-Token` khi gọi endpoint cần tài khoản (`/users/me`, đăng xuất, sơ đồ của tôi, quản lý link). Bị từ chối trên một sơ đồ khi không có tài khoản lẫn link của sơ đồ đó (ví dụ khách mở sơ đồ riêng tư) |
| 403 | Đã biết người gọi (có tài khoản, hoặc có link của chính sơ đồ đó) nhưng không đủ quyền với sơ đồ |
| 404 | Không tìm thấy sơ đồ, phiên bản, link, đường dẫn. Token chia sẻ đã bị thu hồi hoặc hết hạn |
| 405 | Sai method HTTP (header `Allow` liệt kê method hợp lệ) |
| 409 | Lệch phiên bản khi cập nhật, lưu, khôi phục hoặc chụp dữ liệu để xuất. Email hay username đã tồn tại |
| 413 | Tổng dung lượng HTTP body vượt giới hạn |
| 415 | Sai `Content-Type` (API nhận `application/json`) |
| 429 | Vượt hạn mức theo nhóm yêu cầu |
| 503 | Mất kết nối CSDL chính, dịch vụ tạm thời không khả dụng hoặc đã hết khả năng xử lý đồng thời |

## 5. Cách chạy

Cấu hình [Docker Compose ở thư mục gốc](../docker-compose.yml) chạy một ứng dụng với PostgreSQL, Redis và MinIO. Xem [README](../README.md#chạy-thử) để khởi động cụm tách đọc và ghi. Chạy app từ IDE hoặc chạy test cần JDK 21.

Khi chạy lần đầu, tạo `.env` từ `.env.example` nếu chưa có. Điền mật khẩu và khóa riêng trước khi khởi động.

```bash
# Từ thư mục gốc của repository
docker compose up -d --build
```

App chạy ở `http://localhost:8080` (đổi bằng `APP_PORT`). Flyway tự tạo bảng và tài khoản mẫu `uet@gmail.com` / `uet123456` ở lần chạy đầu. Container app có healthcheck gọi `/api/v1/health`.

Để chạy app từ IDE, khởi động riêng CSDL bằng `docker compose up -d postgres`, rồi chạy `DiagramioApplication` (hoặc `./mvnw spring-boot:run`). App tự đọc file `.env`, nên `SPRING_DATASOURCE_URL` phải trỏ đúng cổng `POSTGRES_PORT`. Hai cách chạy dùng chung cổng 8080, không chạy cùng lúc.

| Biến trong `.env` | Ý nghĩa |
| --- | --- |
| `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` | Tài khoản và tên CSDL. Mật khẩu chỉ có tác dụng ở lần đầu tạo volume |
| `POSTGRES_PORT`, `APP_PORT` | Cổng mở ra máy cho CSDL và app |
| `SPRING_DATASOURCE_*` | Kết nối CSDL khi chạy app từ IDE |
| `JWT_SECRET` | Khóa ký JWT, ít nhất 32 ký tự. Bắt buộc đổi khi triển khai thật |

Để đăng nhập bằng tài khoản mẫu và tạo sơ đồ, dùng `curl` và `jq`.

```bash
TOKEN=$(curl -s -X POST localhost:8080/api/v1/auth/login -H "Content-Type: application/json" \
  -d '{"email":"uet@gmail.com","password":"uet123456"}' | jq -r .accessToken)
curl -s -X POST localhost:8080/api/v1/diagrams -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"title":"Shop ERD","diagramType":"ERD"}'
```

### Kiểm thử và cập nhật đặc tả

- Chạy `./mvnw test` khi Docker đang hoạt động để kiểm tra cả ba nhóm.
  - Unit test và kiểm thử controller bằng MockMvc có thể chạy độc lập.
  - Testcontainers có thể bỏ qua một số ca kiểm thử CSDL trong `infrastructure` khi thiếu Docker.
  - Kiểm thử E2E trong `src/test/java/com/diagramio/e2e` chạy ứng dụng với PostgreSQL thật và gọi API qua HTTP với từng vai trò. Nhóm này báo lỗi nếu thiếu Docker. Chạy riêng bằng `./mvnw test -Dtest='com.diagramio.e2e.**'` hoặc bỏ qua bằng `./mvnw test -Dtest='!com.diagramio.e2e.**'`.
  - Dùng JDK mới hơn 21 (ví dụ 25) thì thêm `-DargLine="-Dnet.bytebuddy.experimental=true"` để Mockito chạy được.
- Khi thay đổi API, đối chiếu `curl http://localhost:8080/v3/api-docs.yaml` với [đặc tả trong kho mã](openapi.yaml) và cập nhật những phần liên quan.
- Để thay đổi CSDL, thêm file migration mới dạng `V<số>__mo_ta.sql` (hai dấu gạch dưới) trong `src/main/resources/db/migration`, không sửa các file đã có.

### Liên kết chia sẻ có thời hạn

`POST /api/v1/diagrams/{id}/shares` nhận thêm `expiresAt` dạng ISO-8601 UTC. Bỏ qua hoặc gửi `null` thì link mới hết hạn sau `SHARING_DEFAULT_LINK_TTL` (mặc định `7d`). Thời điểm chỉ định phải lớn hơn thời gian hiện tại. Response tạo, liệt kê và đổi quyền trả thêm `expiresAt`.

`GET /api/v1/diagrams/{id}/shares` trả `PageResponse<ShareResponse>` (sắp xếp `created_at DESC, id DESC`), hỗ trợ `status=all|active|expired` (mặc định `all`), `page` (từ `0`), `size` (`1..100`, mặc định `20`). Link cũ `expires_at = NULL` thuộc nhóm `active`.

Migration V4 giữ `expires_at = NULL` cho link cũ để các link này tiếp tục không hết hạn để tránh làm hỏng liên kết đã phát hành. Đổi quyền không gia hạn link. Chủ sở hữu vẫn xem và thu hồi được link hết hạn. Tại `now >= expiresAt`, URL chia sẻ trả 404. Header `X-Share-Token` không còn cấp quyền, nhưng quyền độc lập từ JWT hoặc sơ đồ công khai vẫn được giữ.

### Cache đọc và đồng bộ giữa các instance

Cache Caffeine nằm ở tầng infrastructure, không cache response hay kết quả quyết định quyền. Mỗi request vẫn kiểm tra quyền. Chỉ cache lần đọc thành công theo ID/token, không cache danh sách hoặc kết quả không tồn tại.

| Biến cấu hình | Mặc định | Ý nghĩa |
|---|---|---|
| `CACHE_MODE` | `disabled` | Dùng `local` cho một instance, `redis` cho nhiều instance có L2 và Pub/Sub, `disabled` để tắt |
| `CACHE_DIAGRAM_MAX_WEIGHT_BYTES` | `67108864` | Trọng số tối đa 64 MiB, ước tính mỗi mục bằng 512 byte metadata cộng 2 byte cho mỗi ký tự JSON và tên |
| `CACHE_DIAGRAM_TTL` | `60s` | Thời gian tối đa giữ sơ đồ từ lúc nạp, không kéo dài khi đọc |
| `CACHE_SHARE_MAX_ENTRIES` | `10000` | Số token tối đa trong cache |
| `CACHE_SHARE_TTL` | `30s` | TTL token, luôn bị giới hạn thêm bởi thời gian còn lại của link |
| `REDIS_HOST`, `REDIS_PORT` | `localhost`, `6379` | Địa chỉ Redis dùng khi `CACHE_MODE=redis` |
| `CACHE_REDIS_CHANNEL`, `CACHE_REDIS_KEY_PREFIX` | `diagramio:cache:invalidation:v1`, `diagramio:cache:` | Kênh Pub/Sub invalidation và tiền tố khóa L2 Redis |

Khóa sơ đồ là UUID. Token dùng khóa SHA-256 trong cache riêng. Không đưa danh tính người gọi vào khóa, không ghi token ra log. Giá trị sơ đồ được sao chép khi vào/ra cache để sửa thất bại không thay đổi dữ liệu cache. Metadata link là bất biến. Dữ liệu token vẫn được kiểm tra hết hạn bằng đồng hồ UTC trên mọi lần sử dụng, kể cả cache hit.

| Thay đổi | Xử lý cache sau commit thành công |
|---|---|
| Sửa nội dung/metadata, công khai/riêng tư, restore | Xóa sơ đồ theo UUID |
| Xóa sơ đồ | Xóa sơ đồ theo UUID và các token thuộc sơ đồ đó. Giữ nguyên token của sơ đồ khác |
| Tạo link | Xóa đúng khóa SHA-256 của token vừa lưu, giữ nguyên các token khác |
| Đổi quyền, thu hồi | Xóa đúng entry cache của link theo `shareId`, giữ nguyên các token khác |
| Hết hạn link | Entry tự hết hạn. Kiểm tra đồng hồ vẫn chặn quyền nếu entry chưa được dọn |
| Rollback | Không công bố dữ liệu chưa commit, không xóa cache vì thay đổi thất bại |

Các lần đọc trong giao dịch bỏ qua cache. Khi nhiều yêu cầu cùng thiếu một khóa, cơ chế singleflight gộp chúng vào một truy vấn và trả cho mỗi bên một bản sao `Diagram` độc lập. Nếu dữ liệu bị vô hiệu hóa khi đang nạp, cache thử lại tối đa một lần. Yêu cầu đã xác thực và đang chạy tiếp tục xử lý.

**Khi chạy nhiều instance**, chọn `CACHE_MODE=redis` để chia sẻ dữ liệu qua Redis L2 và báo xóa mục tương ứng trong L1 bằng Pub/Sub. Nếu Redis tạm gián đoạn, ứng dụng chuyển về PostgreSQL. Chỉ lưu khóa SHA-256 và metadata của liên kết trong Redis. Khi chưa cấu hình đồng bộ, dùng `CACHE_MODE=disabled` trên mọi instance để tránh giữ quyền cũ trong cache cục bộ. Xem `MultiInstanceCacheAndSharingE2eTest` và `MultiInstanceRedisCacheE2eTest`.

### Đo đọc lặp với và không có cache

Các phép đo dưới đây ghi lại những lần thử cục bộ trong quá trình phát triển. [README](../README.md) tổng hợp số liệu từ bốn báo cáo cuối kỳ và lần kiểm tải trên Kaggle.

Test `ReadCacheBenchmarkTest` chạy HTTP thật với PostgreSQL Testcontainers, cùng một sơ đồ công khai khoảng 64 KiB JSON, 40 lượt warm-up rồi 200 lượt đo tuần tự cho từng vai trò/đường truy cập. TTL riêng của benchmark là 10 phút để không lẫn cache hết hạn vào phép đo hot-read. Cơ chế TTL được kiểm tra riêng bằng unit test. Hibernate đếm toàn bộ prepared SQL statements trong khoảng đo. Số SQL được assert, độ trễ chỉ báo cáo để tránh test phụ thuộc tốc độ máy. Cache đã nóng nên kỳ vọng 0 SQL cho các lượt đo, không có nghĩa cold start hoặc workload có ghi cũng không truy vấn.

```bash
./mvnw -q -Dtest=ReadCacheBenchmarkTest -Dcache.mode=disabled test
./mvnw -q -Dtest=ReadCacheBenchmarkTest -Dcache.mode=local test
```

Chạy hai lệnh lần lượt trên cùng tập dữ liệu, giữ nguyên TTL và tránh chạy tải khác cùng lúc. Các dòng `CACHE_BENCH` in mode, số lượt, số SQL, mean/p50/p95 HTTP theo ms. Đây là smoke benchmark cục bộ, không thay thế kiểm thử tải đồng thời trong [README](../README.md).

Ngày 16/11/2026, nhóm đo lần lượt hai cấu hình trên Windows, JDK 21.0.4 và PostgreSQL `15-alpine` qua Docker Desktop. Máy không chạy tải khác trong lúc đo.

| Kịch bản | SQL/200 lượt, tắt → bật | Mean HTTP ms, tắt → bật | p95 HTTP ms, tắt → bật |
|---|---|---|---|
| Owner qua JWT | 200 → 0 | 13,933 → 6,230 | 16,770 → 8,014 |
| Editor qua header token | 400 → 0 | 15,774 → 4,048 | 19,875 → 5,777 |
| Viewer qua header token | 400 → 0 | 14,446 → 3,152 | 19,027 → 4,218 |
| Anonymous xem công khai | 200 → 0 | 9,141 → 2,873 | 12,732 → 4,062 |
| URL chia sẻ | 400 → 0 | 12,384 → 3,213 | 15,140 → 4,359 |

Trong 1.000 lượt hot-read, SQL giảm từ 1.600 xuống 0 (100%). Mean giảm khoảng 55–78%, p95 giảm khoảng 52–78%. Đây là số đo quan sát của một lượt so sánh, gồm chi phí HTTP/serialize và mạng Docker cục bộ, không phải cam kết độ trễ production.

Trên một instance, `ReadCacheTest`, `ReadCacheAdaptersTest`, `ReadCacheE2eTest` (với `-Dcache.mode=local`), `RestoreAtomicityIntegrationTest` và `ShareExpiryMigrationTest` xác nhận owner/editor/viewer/anonymous, hết hạn đúng ranh giới thời gian, giữ link cũ `expires_at = NULL` khi nâng V3 → V4, đổi quyền/thu hồi, chuyển riêng tư, restore, xóa cascade, rollback và race khi nạp lại cache.

### Kiểm chứng cache và chia sẻ trên nhiều instance

- `MultiInstanceCacheAndSharingE2eTest` khởi chạy hai instance Spring Boot độc lập dùng chung PostgreSQL Testcontainer.
  - Khi `CACHE_MODE=disabled` trên cả hai instance, thao tác sửa nội dung, restore qua `X-Share-Token`, chuyển công khai/riêng tư, đổi quyền link (`edit` ↔ `view`), thu hồi link, hết hạn link, link cũ không thời hạn (`expires_at = NULL`) và xóa sơ đồ trên instance A được instance B phản ánh ngay ở request kế tiếp.
  - Khi bật `CACHE_MODE=local` trên cả hai instance, kiểm thử xác nhận instance B vẫn trả dữ liệu cũ và token đã thu hồi từ cache cục bộ của chính nó cho tới hết TTL, chứng minh bắt buộc phải để `CACHE_MODE=disabled` khi chưa có đồng bộ invalidation liên instance.
- Trong **thực nghiệm Compose và Nginx** ngày 30/11/2026, nhóm dựng đầy đủ `postgres`, `backend1`, `backend2` (`CACHE_MODE=disabled`) và `nginx` trên cổng `127.0.0.1:8088`, chạy kiểm thử HTTP qua load balancer. Log Nginx xác nhận request luân phiên qua cả hai upstream (`172.22.0.3:8080` và `172.22.0.4:8080`), `shareUrl` giữ đúng host/port qua `X-Forwarded-*`, `/actuator/prometheus` bị chặn `404` tại Nginx, và toàn bộ luồng restore, đổi quyền, thu hồi, chuyển riêng tư, xóa sơ đồ nhất quán giữa hai backend.

### Tải trực tiếp từ MinIO và cache Redis

- Với **Anti-Corruption Layer (ACL)**, tầng `domain` giữ thuần Java qua các port `ExportRenderer`, `ExportStorage`, `DiagramObjectStorage`, `ExportJobRepository`. Tầng `infrastructure` bọc render `JSON`/`SVG`/`PNG` (thuần Java, không phụ thuộc native `java.awt`/X11) và MinIO SDK (`MinioExportStorageAdapter` với client nội bộ + client ký URL công khai).
- **Valet Key** cho phép tải tệp qua URL ký sẵn.
  - `GET /api/v1/diagrams/{id}/download-url?format=json|svg|png` kiểm tra quyền qua `DiagramAccess` rồi cấp Pre-signed URL ngắn hạn (mặc định `60s`, tối đa `300s`, chỉ cho phép `GET`) để client tải trực tiếp từ MinIO.
  - `GET /api/v1/exports/{jobId}` trả về trạng thái job và cấp Pre-signed URL khi job `COMPLETED` (không lộ `objectKey`), tái kiểm tra quyền xem sơ đồ hiện tại trên mọi lượt gọi.
  - Bật bằng `STORAGE_MINIO_ENABLED=true`, `STORAGE_MINIO_ENDPOINT`, `STORAGE_MINIO_PUBLIC_ENDPOINT`, `STORAGE_MINIO_ACCESS_KEY`, `STORAGE_MINIO_SECRET_KEY`, `STORAGE_MINIO_BUCKET`, `STORAGE_MINIO_PRESIGN_TTL`. Đã cấu hình sẵn dịch vụ `minio` và `redis`/`redis-cache` trong `docker-compose.yml` và `deploy/multi-instance/compose.yml`.
- **Thực nghiệm 3 ngày 13/12/2026 (`Experiment3ValetKeyAndRedisBenchmarkTest`)** chạy trực tiếp trên `postgres:15-alpine`, `redis:7.4-alpine`, `cgr.dev/chainguard/minio:latest` (chi tiết tại [docs/bao-cao-thuc-nghiem-3-valet-key-cache.md](bao-cao-thuc-nghiem-3-valet-key-cache.md)).
  - Khi tải sơ đồ khoảng 1,9 MB (40 mẫu tuần tự và 10 luồng đồng thời), số byte qua Spring Boot giảm từ `75.997.080 B` xuống `28.234 B` (**offload 99,963%** sang MinIO).
  - Khi dùng cache nhiều instance (`disabled` → `redis`, 100 lượt đọc luân phiên và 3 lượt ghi), số câu SQL giảm từ `143` xuống `9` (**-93,71%**), hit-rate tổng L1+L2 đạt **97,81%**, thông lượng tăng từ `132,67` lên `256,96 req/s` (**+93,68%**), độ trễ mean giảm từ `7,086 ms` xuống `3,317 ms`.

### Truy vấn danh sách và chỉ mục V6

Khi phân trang theo số trang, danh sách cá nhân và công khai trả metadata và tổng số bằng **một SQL** dùng CTE `NOT MATERIALIZED`. Trang rỗng vẫn trả đúng tổng số. Thứ tự là `updated_at DESC, id DESC`, không tải cột JSON `data`. Tìm kiếm coi `%`, `_` và `!` trong tên là ký tự thông thường.

Migration `V6__optimize_diagram_listing.sql` bổ sung index `(owner_id, updated_at DESC, id DESC)`, `(owner_id, diagram_type, updated_at DESC, id DESC)`, index riêng cho sơ đồ công khai, GIN `pg_trgm` trên `UPPER(title)` và index `diagram_shares.diagram_id`. Index owner đơn cũ được thay bằng index có cùng tiền tố. V4 thời hạn chia sẻ và V5 token family giữ nguyên. V6 không đổi dữ liệu hoặc hợp đồng API.

Dùng JDK 21 tại thư mục gốc của bản `41ab062` để chạy lại phép đo V6. Script trích SQL từ `DiagramRepositoryAdapter` trước khi nhóm tách CQRS. Từ bản tích hợp, SQL nằm trong `DiagramQueryRepositoryAdapter`.

```powershell
./scripts/performance/Run-DiagramListingBenchmark.ps1 -Java 'C:/Program Files/Java/jdk-21/bin/java.exe'
```

Mặc định script tạo PostgreSQL 16.4 cục bộ trên `127.0.0.1:55433`, dùng database tạm có tên ngẫu nhiên rồi xóa database đó và dừng server sau khi chạy. Có thể cung cấp `-JdbcUrl`, `-DbUser`, `-DbPassword`, `-PostgresJdbcJar` để dùng một server khác. Tài khoản cần quyền tạo database. Script không ghi dữ liệu vào database được chỉ định trong URL.

[Thư mục kết quả](performance) chứa CSV tổng hợp, mẫu đo từng lượt, môi trường và `EXPLAIN (ANALYZE, BUFFERS, SETTINGS)`. Benchmark đọc trực tiếp mẫu SQL của bản V6 trong `DiagramRepositoryAdapter`, kiểm tra ID/tổng số trả về, so sánh baseline cũ, truy vấn mới trước index và sau V6. Đây là phép đo JDBC tuần tự với cache đã nóng, không bao gồm HTTP hoặc thời gian lấy connection. Không dùng số này thay cho thông lượng tải đồng thời của hệ thống.

Số đo ngày 30/11/2026 trên PostgreSQL 16.4, JDK 21.0.8, 100.000 sơ đồ và 100.000 link, 10 lượt warm-up rồi 30 mẫu mỗi kịch bản. Bảng dưới so sánh **cùng truy vấn production 1 SQL**, trước và sau V6.

| Kịch bản | Median ms, trước → sau | p95 ms, trước → sau |
|---|---|---|
| Danh sách cá nhân | 7,084 → 1,456 | 8,110 → 1,573 |
| Cá nhân, lọc loại | 6,523 → 1,220 | 7,216 → 1,353 |
| Cá nhân, tìm tên | 5,796 → 1,396 | 6,201 → 1,587 |
| Danh sách công khai | 13,201 → 0,789 | 14,206 → 1,021 |
| Cá nhân, offset 10.000 | 8,598 → 2,617 | 9,932 → 2,892 |
| Cá nhân, offset vượt dữ liệu | 8,173 → 8,411 | 9,450 → 9,447 |
| Link theo diagram_id | 3,906 → 0,250 | 4,359 → 0,450 |

EXPLAIN xác nhận truy vấn tìm tên dùng GIN `idx_diagrams_title_upper_trgm`. Tra link chuyển từ sequential scan sang bitmap index scan trên `idx_diagram_shares_diagram_id`. Trang vượt dữ liệu vẫn phải đi qua offset nên không cải thiện median trong lần đo này. CSV lưu đủ các kịch bản, kể cả không có kết quả. Baseline cũ được dựng lại riêng và không bảo đảm thứ tự. Đây là kết quả một lần chạy, chưa phải cam kết hiệu năng production.

Dùng lệnh sau trên bản `41ab062` để kiểm tra danh sách và nâng cấp schema.

```bash
./mvnw -Dtest=DiagramListingMigrationTest,DiagramPaginationIntegrationTest,DiagramControllerTest,DiagramServiceTest,DiagramE2eTest,ArchitectureTest test
```

Các test database phải thực sự chạy trên PostgreSQL. Kiểm tra báo cáo Surefire để tránh coi test bị skip là đạt. `DiagramListingMigrationTest` kiểm tra nâng V5 lên V6 giữ nguyên sơ đồ, link cũ/mới, snapshot, token family, checksum Flyway và xóa cascade.

Ngày 30/11/2026, các suite ở lệnh trên đều đạt trên JDK 21 và PostgreSQL thật. Toàn bộ `mvn test` chạy 636 test, 633 đạt, 3 thất bại, không có lỗi thực thi hoặc test bị bỏ qua. Ba thất bại auth/cache đã được tái hiện trên main `88fed65` trước thay đổi này. Chi tiết trong [validation.txt](performance/validation.txt).

## 6. Tài liệu liên quan

- [Đặc tả OpenAPI 3.1](openapi.yaml) có thể xem bằng [Swagger Editor](https://editor.swagger.io) hoặc extension OpenAPI của VS Code.
- [Sơ đồ luồng nghiệp vụ](luong-nghiep-vu.md) mô tả xác thực, phân quyền, cập nhật sơ đồ, phiên bản và chia sẻ.
- [Hướng dẫn giám sát](huong-dan-giam-sat-metrics.md) mô tả độ trễ, tỷ lệ lỗi và kết nối HikariCP qua Prometheus và Spring Boot Actuator.
- [Báo cáo phân trang](bao-cao-cursor-pagination.md) so sánh OFFSET và cursor bằng `EXPLAIN ANALYZE`. Xem [dữ liệu đo](performance/cursor).
- [Thực nghiệm 3](bao-cao-thuc-nghiem-3-valet-key-cache.md) kiểm tra ACL, Valet Key và Redis ở nhiều instance. Xem [dữ liệu đo](performance/experiment3).
- [Kiểm tải trên Kaggle](../Kiểm%20tải.ipynb) so sánh `35503aa` với `e0e7dfc` trong lần chạy đã lưu.
- [Xuất tệp bất đồng bộ](async-export.md) mô tả việc nhận yêu cầu, lưu snapshot và chuyển việc cho worker.
