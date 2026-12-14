# Báo cáo Thực nghiệm 4: Throttling, Bulkhead và Chaos Circuit Breaker

- **Người phụ trách:** Tuấn Phong trên nhánh `TuanPhong_branch`
- **Thời điểm đo:** `2026-12-14T08:37:05Z` đến `2026-12-14T08:43:39Z`
- **Tệp số liệu gốc:** [throttling-results.csv](performance/experiment4/throttling-results.csv), [bulkhead-isolation-results.csv](performance/experiment4/bulkhead-isolation-results.csv), [chaos-replica-timeline.csv](performance/experiment4/chaos-replica-timeline.csv), [chaos-summary.csv](performance/experiment4/chaos-summary.csv), [environment.txt](performance/experiment4/environment.txt)

## 1. Mục tiêu và phạm vi kiểm chứng

Thực nghiệm 4 đo trực tiếp trên cụm Docker Compose multi-instance tại [compose.yml](../deploy/multi-instance/compose.yml) gồm `nginx`, `backend-command`, `backend-query`, `postgres-primary`, `postgres-replica`, `redis-cache`, `minio`, `prometheus` và `grafana` để kiểm chứng bốn cơ chế phòng vệ:

1. **Rate limit và throttling theo tầng trước Nginx:** xác thực Nginx ghi đè `X-Forwarded-For` bằng `$remote_addr` để chặn vét cạn đăng nhập tại `10 req/phút` và chặn quá tải đọc theo ngưỡng `60 req/phút` cho khách vãng lai hoặc `200 req/phút` cho user đã đăng nhập bằng HTTP `429`.
2. **Cô lập tài nguyên bằng Bulkhead:** flood `POST /api/v1/auth/login` vào `BCryptPasswordHasher` với khoang `bcrypt` giới hạn `max-concurrent-calls=4` và `max-wait-duration=150ms`, đo khả năng từ chối nhanh `503` mà vẫn giữ nguyên `200 OK` cho luồng đọc sơ đồ chạy song song.
3. **Chaos Test Circuit Breaker cho Read Replica, Redis và MinIO:** dừng và khởi động lại từng container phụ thuộc khi hệ thống đang phục vụ, theo dõi chuyển trạng thái `closed -> open -> half_open -> closed` trên Prometheus, độ trễ fallback và phản hồi `/api/v1/health` không đánh sập service khi phụ thuộc phụ tạm ngừng.

## 2. Môi trường và phương pháp đo

| Thành phần | Giá trị quan sát |
|---|---|
| Máy host và CPU | macOS 27.2.1 `arm64`, 8 CPU logic |
| Runtime ứng dụng | Java 21 JRE Alpine trên Spring Boot 3.4.5 |
| Hạ tầng Compose | `nginx:1.28-alpine`, `postgres:15-alpine` Primary và Replica, `redis:7.4-alpine`, `cgr.dev/chainguard/minio:latest` |
| Giám sát | `prom/prometheus:v2.55.1` scrape `backend-command:8080` và `backend-query:8080` mỗi `5s`, `grafana/grafana:11.4.0` |
| Tham số Bulkhead `bcrypt` | `max-concurrent-calls = 4`, `max-wait-duration = 150ms` |
| Tham số Circuit Breaker | `sliding-window-size = 10`, `minimum-number-of-calls = 5`, `failure-rate-threshold = 50%`, `wait-duration-in-open-state = 10s`, `permitted-number-of-calls-in-half-open-state = 3` |

Lệnh dựng cụm multi-instance và kiểm tra cấu hình trước khi đo:

```bash
cd deploy/multi-instance
cp .env.example .env
docker compose up -d --build --wait
```

## 3. Kết quả Phần A: Rate Limit và Throttling qua Nginx

| Kịch bản | Tổng request | Lượt qua filter | Mã hợp lệ | Lượt bị chặn `429` | Mean hợp lệ ms | Mean `429` ms | p95 `429` ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| `AUTH_RATE_LIMIT_NGINX` | 25 | 10 | 401 | 15 | 85,700 | 2,027 | 3,261 |
| `ANON_READ_THROTTLING_NGINX` | 85 | 60 | 200 | 25 | 8,189 | 3,212 | 2,691 |
| `USER_READ_THROTTLING_NGINX` | 230 | 199 | 200 | 31 | 5,121 | 2,817 | 1,815 |

### Phân tích Phần A

- **Chống giả mạo `X-Forwarded-For` hiệu quả:** Ở kịch bản `AUTH_RATE_LIMIT_NGINX`, client cố tình gửi `X-Forwarded-For: 1.2.3.4` qua cổng Nginx `8088`, nhưng Nginx ghi đè bằng địa chỉ kết nối thật nên `RateLimitFilter` đếm dồn vào một bucket IP duy nhất. Đúng 10 lượt đầu chạm xuống BCrypt và trả `401` trong `85,7 ms` trung bình, 15 lượt kế tiếp bị từ chối ở filter với mã `429` chỉ trong `2,027 ms` trung bình.
- **Phân tầng hạn mức đọc giữa anonymous và user đăng nhập:** Luồng đọc không token cho phép đúng 60 lượt rồi chặn 25 lượt vượt ngưỡng bằng `429`. Luồng có Bearer token giữ mức cho phép cao hơn gấp 3 lần với 199 lượt thành công trong cùng cửa sổ `200 req/phút` đã trừ 1 lượt warmup trước đó và chặn 31 lượt dư ở mức `2,817 ms`.

## 4. Kết quả Phần B: Cô lập `BCrypt` Bulkhead trên `backend-command`

Để vượt qua rate limit theo IP và ép tải đồng thời vào `BCryptPasswordHasher`, 20 worker chạy trong mạng nội bộ `diagramio-multi_private` xoay vòng `X-Forwarded-For` và xoay vòng 12 email người dùng khác nhau để tránh khóa hàng `SELECT ... FOR UPDATE` trên một tài khoản duy nhất. Song song với luồng flood login là 4 worker đọc `GET /api/v1/diagrams/{id}` trên `backend-command:8080` và 4 worker đọc trên `backend-query:8080`.

| Giai đoạn và luồng | Thời lượng s | Tổng request | RPS | `200` | `401` | `503` | Mean ms | p50 ms | p95 ms | Mean `503` ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `BASELINE_READ_BACKEND_COMMAND` | 12,01 | 1.946 | 161,97 | 1.946 | 0 | 0 | 4,151 | 2,175 | 7,445 | 0,000 |
| `BASELINE_READ_BACKEND_QUERY` | 12,01 | 1.971 | 164,05 | 1.971 | 0 | 0 | 3,825 | 1,888 | 5,196 | 0,000 |
| `UNDER_FLOOD_AUTH_LOGIN` | 24,94 | 210 | 8,42 | 0 | 182 | 28 | 2.251,312 | 2.206,435 | 3.503,777 | 1.945,838 |
| `UNDER_FLOOD_READ_BACKEND_COMMAND` | 24,94 | 928 | 37,20 | 928 | 0 | 0 | 74,513 | 79,061 | 85,429 | 0,000 |
| `UNDER_FLOOD_READ_BACKEND_QUERY` | 24,94 | 3.892 | 156,03 | 3.892 | 0 | 0 | 1,888 | 1,294 | 5,430 | 0,000 |

### Phân tích Phần B

- **Khoang `bcrypt` giới hạn đúng 4 lượt xử lý song song:** Khi 20 luồng đồng loạt gửi yêu cầu đăng nhập vào `backend-command:8080`, Prometheus ghi nhận `resilience4j_bulkhead_max_allowed_concurrent_calls{name="bcrypt"} = 4.0`, `resilience4j_bulkhead_available_concurrent_calls{name="bcrypt"}` tụt về `0.0` và `http_server_requests_seconds_count{uri="/api/v1/auth/login",status="503"}` đạt `28.0`, khớp đúng `28` phản hồi `503` phía client.
- **Luồng đọc trên chính `backend-command` không bị kéo sập:** Dù chịu tải BCrypt bão hòa trên `1.0 vCPU` khiến p95 đọc trên `backend-command` tăng từ `7,445 ms` lên `85,429 ms`, toàn bộ `928/928` yêu cầu đọc vẫn trả `200 OK` và `0` lỗi `503`.
- **Tách CQRS giữ ổn định tuyệt đối cho `backend-query`:** Nhờ Nginx định tuyến `GET` về `backend-query` và `POST` về `backend-command`, luồng đọc trên `backend-query` đạt `3.892/3.892` lượt `200 OK` ở mức `156,03 RPS` với p95 `5,430 ms`, gần như giữ nguyên so với mức baseline `5,196 ms`.

## 5. Kết quả Phần C: Chaos Test Circuit Breaker và Health Check

### 5.1 Diễn biến theo thời gian khi dừng `postgres-replica`

Luồng đọc `GET /api/v1/diagrams/public?pagination=cursor&size=20` đi qua Nginx vào `backend-query` trong `80s`, xen kẽ dừng container `postgres-replica` tại giây 16 và bật lại tại giây 48.

| Giây | Pha | Trạng thái CB Prometheus | Lượt chặn tăng thêm | `/api/v1/health` status | `readReplica` health | Số `200` cửa sổ | Số lỗi cửa sổ | p95 cửa sổ ms |
|---:|---|---|---:|---|---|---:|---:|---:|
| 0..12 | `CLOSED_WARMUP` | `closed` | 0 | `UP` | `UP` | 25 | 0 | 19,31..39,62 |
| 16 | `OPEN_REPLICA_STOPPED` | `closed` | 0 | `UP` | `DOWN` | 6 | 1 | 41,18 |
| 20..32 | `OPEN_REPLICA_STOPPED` | `closed` | 0 | `UP` | `DOWN` | 4 | 0 | 3.020,19..3.267,37 |
| 36 | `OPEN_REPLICA_STOPPED` | `open` | 0 | `UP` | `DOWN` | 5 | 0 | 2.433,93 |
| 40..44 | `OPEN_REPLICA_STOPPED` | `open` | 11 | `UP` | `DOWN` | 15 | 0 | 15,99..20,64 |
| 48..52 | `RECOVERY_REPLICA_STARTED` | `half_open` | 21 | `UP` | `UP` | 16 | 0 | 16,30 |
| 56..80 | `RECOVERY_REPLICA_STARTED` | `closed` | 21 | `UP` | `UP` | 60 | 0 | 14,31..42,52 |

- Trước giây 16, `readReplica` ở trạng thái `closed`, p95 ổn định từ `19,31 ms` đến `39,62 ms`.
- Khi dừng `postgres-replica` ở giây 16, có đúng 1 request đang mở kết nối dở gặp lỗi, còn 5 lượt đọc kế tiếp bị timeout kết nối Hikari `~3s` rồi được `ReplicationRoutingDataSource` chuyển sang `postgres-primary` để vẫn trả `200 OK`.
- Từ giây 36 đến 44, sau khi đủ `minimum-number-of-calls = 5`, mạch `readReplica` mở sang `open` với `21` lượt bỏ qua Replica trong `0 ms` ở cả pha mở và lúc chuyển tiếp, giúp p95 đọc qua Primary fallback rơi ngay xuống `15,99 ms` đến `20,64 ms` với `0` lỗi.
- Khi bật lại `postgres-replica` ở giây 48, `readReplica` chuyển qua `half_open` rồi tự động về `closed` ở giây 56. Suốt thời gian sự cố, `/api/v1/health` vẫn trả HTTP `200` với `status = UP` và `readReplica = DOWN`.

### 5.2 Tổng hợp Chaos cho cả 3 phụ thuộc: Read Replica, Redis và MinIO

| Phụ thuộc | Tổng request lúc sập | `200 OK` | `503` | Lỗi khác | p95 lúc sập ms | Health khi sập | `status` chung khi sập | Trạng thái sau kiểm tra hồi phục |
|---|---:|---:|---:|---:|---:|---|---|---|
| `readReplica` | 129 | 128 | 0 | 1 | 841,773 | `DOWN` | `UP` | `closed` |
| `redisCache` | 10 | 10 | 0 | 0 | 2.055,140 | `DOWN` | `UP` | `open` lúc chụp nhanh, `closed` ở lượt kiểm chứng L1 miss kế tiếp |
| `minioStorage` | 10 | 0 | 10 | 0 | 3.132,657 | `DOWN` | `UP` | `closed` |

- **Redis Cache fail-open 100%:** Khi dừng `redis-cache`, toàn bộ `10/10` lượt đọc sơ đồ mới chưa có trong L1 đều fallback sạch về PostgreSQL và trả `200 OK`, không ném ngoại lệ ra API. Ở vòng đo tự động trong `chaos-summary.csv`, `prom_cb_state` ghi nhận ngay sau khi bật container vẫn còn `open` trước khi cửa sổ chờ hoàn tất; ở lần kiểm tra bổ sung ngay sau đó bằng 4 key chưa cache L1, cả `backend-query:8080` và `backend-command:8080` đều xác nhận `redisCache` trở về `closed` cùng `/api/v1/health` báo `redis = UP`.
- **MinIO Storage fail-fast kèm `Retry` và `503`:** Khi dừng `minio`, chuỗi độ trễ của 10 lượt gọi `GET /api/v1/diagrams/{id}/download-url?format=json` lần lượt là `5.353,3 ms`, `418,6 ms`, `13,6 ms`, `5,7 ms`, `5,0 ms`, `5,4 ms`, `2,5 ms`, `4,7 ms`, `6,0 ms` và `21,9 ms`. Lượt đầu chạy hết 3 lần thử của Retry mới ném `503`, lượt thứ hai chạm đủ 5 call mở mạch `minioStorage` sang `open`, và từ lượt thứ ba trở đi `@Retry` bỏ qua `CallNotPermittedException` để fail-fast chỉ trong `2,5 ms` đến `21,9 ms` thay vì tiếp tục treo `~5,3s`.
- **Không kéo sập health check của cụm:** Cả ba `DependencyHealthCheck` gồm `readReplica`, `redis` và `minio` đều cấu hình `critical() = false`, nên `/api/v1/health` phản ánh đúng thành phần đang `DOWN` mà vẫn giữ `status = UP` và HTTP `200` để Nginx không cắt nhầm các luồng đọc/ghi cốt lõi.

## 6. Ghi chú sửa lỗi vận hành Compose phát hiện trong lúc đo

Trong quá trình khởi chạy cụm Compose trên Docker Desktop macOS, hai script [init-primary.sh](../deploy/multi-instance/postgres/init-primary.sh) và [start-replica.sh](../deploy/multi-instance/postgres/start-replica.sh) ban đầu đang lưu mode `100644` thiếu quyền thực thi, khiến container `postgres-primary` không chạy được script khởi tạo user `replicator` và `pg_hba.conf`. Sau khi cấp quyền thực thi `chmod +x`, toàn bộ 9 container đều lên trạng thái healthy.
