# Báo cáo Thực nghiệm 3: Valet Key (MinIO), ACL và Distributed Redis Cache

- **Người phụ trách:** Trần Đức Mạnh (`manh-branch`)
- **Thời điểm đo:** `2026-12-13T11:43:03Z`
- **Tệp số liệu gốc:** [valet-key-results.csv](performance/experiment3/valet-key-results.csv), [redis-cache-results.csv](performance/experiment3/redis-cache-results.csv), [environment.txt](performance/experiment3/environment.txt)

## 1. Mục tiêu và phạm vi triển khai

Thực nghiệm 3 kiểm chứng ba thành phần kiến trúc mới hoàn thiện ở giai đoạn 2 trên `manh-branch`:

1. **Anti-Corruption Layer (ACL) cho lưu trữ và xuất sơ đồ:**
   - Tầng `domain` giữ hoàn toàn thuần Java qua các port `ExportRenderer`, `ExportStorage`, `DiagramObjectStorage`, `ExportJobRepository` và dịch vụ `DiagramDownloadService`, `ExportQueryService` (không import MinIO SDK, OkHttp, Spring hay Redis).
   - Tầng `infrastructure` cài đặt `DiagramExportRendererAdapter` (xuất JSON, SVG escape XML chống XSS, và PNG bằng rasterizer thuần Java không phụ thuộc native `java.awt`/font X11) và `MinioExportStorageAdapter` bọc MinIO SDK với cặp client nội bộ/public tách biệt để ký SigV4 khớp `Host` bên ngoài.
2. **Valet Key (MinIO Pre-signed URL):**
   - `GET /api/v1/diagrams/{id}/download-url?format=json|svg|png` và `GET /api/v1/exports/{jobId}` luôn kiểm tra quyền qua `DiagramAccess` (owner, sơ đồ công khai, hoặc `X-Share-Token` còn hạn) rồi mới cấp Pre-signed URL ngắn hạn (mặc định TTL `60s`, tối đa `300s`), chỉ cho phép `GET` đúng một object, không lộ `objectKey` trong payload job.
3. **Đồng bộ `ReadCache` nhiều instance (`CACHE_MODE=redis`):**
   - Kết hợp L1 Caffeine + L2 Redis (`RedisCacheBackplane`) + kênh Redis Pub/Sub invalidation.
   - Bảo đảm không lưu `shareToken` thô vào Redis (chỉ lưu khóa băm SHA-256 + metadata và dựng lại bằng token từ caller khi hit), không dùng `KEYS`/`SCAN`, invalidation đúng phạm vi (`diagramDeleted`, `shareChangedById`), đồng bộ singleflight và fail-open về PostgreSQL khi Redis gián đoạn.

## 2. Môi trường và phương pháp đo

| Thành phần | Giá trị quan sát |
|---|---|
| Hệ điều hành / CPU | Windows 11 (`amd64`), 20 logical processors |
| JDK / Spring Boot | Java 21.0.4, Spring Boot 3.4.5 |
| Containers (Testcontainers) | `postgres:15-alpine`, `redis:7.4-alpine`, `cgr.dev/chainguard/minio:latest` |
| Kịch bản Phần A (Valet Key) | 1 sơ đồ công khai ~`1,9 MB` (`1.899.927 B` qua API `/diagrams/{id}`), 5 lượt warm-up, 40 lượt đo tuần tự (`conc=1`) và 40 lượt đồng thời (`conc=10`), `Accept-Encoding: identity` |
| Kịch bản Phần B (Multi-instance Cache) | 2 instance Spring Boot độc lập dùng chung PostgreSQL + Redis (`CACHE_MODE=disabled` vs `redis`), 5 sơ đồ (~16 KiB) + 5 link `view`, 100 lượt đọc luân phiên 2 instance xen kẽ 3 lượt cập nhật gây invalidation |

Lệnh chạy lại thực nghiệm:

```powershell
./mvnw.cmd test '-Dtest=Experiment3ValetKeyAndRedisBenchmarkTest' '-Dexperiment3.samples=40' '-Dexperiment3.concurrency=10' '-Dexperiment3.cacheSamples=100' '-Dexperiment3.outputDir=docs/performance/experiment3'
```

## 3. Kết quả Phần A — Offload payload ~1,9 MB qua Valet Key (MinIO) vs qua Backend

| Kịch bản | Samples | Conc | Tổng byte qua Spring Boot | Tổng byte qua MinIO | Backend Offload | RPS | Mean (ms) | p50 (ms) | p95 (ms) | Tổng server processing (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `BACKEND_DIRECT_SEQ` | 40 | 1 | `75.997.080` | `0` | — | 27,34 | 36,564 | 33,792 | 54,563 | 1371,112 |
| `VALET_KEY_SEQ` | 40 | 1 | `28.234` | `75.914.800` | **99,963%** | 21,14 | 47,288 | 45,937 | 52,097 | 1201,355 |
| `BACKEND_DIRECT_CONC_10` | 40 | 10 | `75.997.080` | `0` | — | 82,78 | 114,597 | 115,311 | 157,713 | 4441,299 |
| `VALET_KEY_CONC_10` | 40 | 10 | `28.234` | `75.914.800` | **99,963%** | 54,05 | 178,796 | 180,056 | 204,427 | 3984,901 |

### Phân tích Phần A

- **Giảm băng thông egress của Spring Boot đạt 99,963%:** Với 40 lượt tải, backend truyền thống phải gánh `75.997.080 B` (~`72,48 MiB`), trong khi Valet Key chỉ trả metadata URL qua Spring Boot với tổng `28.234 B` (~`27,57 KiB`, trung bình `705,85 B/request`) và đẩy toàn bộ `75.914.800 B` (~`72,40 MiB`) sang MinIO phục vụ trực tiếp.
- **Đánh đổi độ trễ trên loopback (2 round-trip):** Vì client thực hiện 2 bước tuần tự (`GET /download-url` rồi `GET` sang MinIO) và mỗi lần `download-url` ở `CACHE_MODE=disabled` vẫn gọi `DiagramAccess` đọc sơ đồ + `statObject` kiểm tra artifact trên MinIO trước khi ký URL, độ trễ end-to-end trong môi trường localhost của Valet Key cao hơn tải thẳng (mean `47,29 ms` vs `36,56 ms` tuần tự; `178,80 ms` vs `114,60 ms` với 10 luồng), dù thời gian xử lý phía Spring Boot (`server_ms`) đã thấp hơn (`1201,36 ms` vs `1371,11 ms` tuần tự; `3984,90 ms` vs `4441,30 ms` đồng thời).
- **Ý nghĩa triển khai:** Khi client tải qua mạng WAN tốc độ thấp hoặc xuất định dạng nặng (SVG/PNG) hoặc đi cùng async Export Worker, Valet Key giải phóng thread Tomcat và băng thông egress của cụm backend khỏi việc giữ kết nối để truyền tệp lớn.

## 4. Kết quả Phần B — `ReadCache` nhiều instance (`disabled` vs `redis`)

| Chế độ cache | Lượt đọc | Lượt ghi invalidation | Tổng SQL (2 instance) | L1 hits / misses | L2 hits / misses | Pub/Sub sent / recv | Hit-rate tổng | RPS | Mean (ms) | p50 (ms) | p95 (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `disabled` | 100 | 3 | `143` | 0 / 0 | 0 / 0 | 0 / 0 | 0,00% | 132,67 | 7,086 | 6,360 | 10,427 |
| `redis` | 100 | 3 | `9` | 126 / 11 | 8 / 3 | 3 / 3 | **97,81%** | **256,96** | **3,317** | **2,611** | **7,335** |

### Phân tích Phần B

- **Giảm truy vấn PostgreSQL 93,71%:** Số câu SQL trên 2 instance giảm từ `143` xuống `9` (giảm `15,89 lần`); 9 truy vấn còn lại đến từ 3 lần cập nhật ghi DB và phần miss bắt buộc ngay sau khi cache vừa bị invalidation.
- **Hit-rate L1 + L2 đạt 97,81%:** Trong `137` lần tra cache (`126` hit L1 tại chỗ, `11` miss L1), có `8` lần hit ngay trên Redis L2 mà không cần truy vấn PostgreSQL và chỉ `3` lần miss L2 buộc phải đọc lại từ DB sau khi ghi.
- **Thông lượng tăng gần gấp đôi, độ trễ giảm mạnh:** RPS tăng từ `132,67` lên `256,96 req/s` (**+93,68%**), mean giảm từ `7,086 ms` xuống `3,317 ms` (**-53,19%**), p50 giảm từ `6,360 ms` xuống `2,611 ms` (**-58,95%**), và p95 giảm từ `10,427 ms` xuống `7,335 ms` (**-29,65%**).
- **Đồng bộ Pub/Sub chính xác:** 3 lần ghi trên instance A phát ra `3` bản tin invalidation và instance B nhận đủ `3` bản tin để xóa L1 đúng phạm vi.

## 5. Kiểm chứng chức năng & tính đúng đắn liên quan

- `MinioValetKeyE2eTest`: xác nhận tải trực tiếp JSON/SVG/PNG qua MinIO không cần header xác thực, giải mã PNG bằng `ImageIO.read`, MinIO từ chối `PUT`/`DELETE` (`403`), ma trận quyền `DiagramAccess` (owner, public, private, other, share view/edit, share hết hạn, share thu hồi, xóa sơ đồ), `GET /api/v1/exports/{jobId}` cho mọi trạng thái job không rò rỉ `objectKey`, và URL ký với TTL 2 giây hết hiệu lực (`403`) sau 2,6 giây.
- `MultiInstanceRedisCacheE2eTest`: xác nhận 0 SQL trên instance B khi hit L2 Redis, đồng bộ invalidation khi sửa/restore/privatize/đổi quyền/thu hồi/xóa sơ đồ, cô lập phạm vi thu hồi share 1 giữ nguyên share 2 ấm trên instance B, và fail-open về PostgreSQL khi container Redis bị dừng giữa chừng.
