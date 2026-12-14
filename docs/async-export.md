# Async Export — hợp đồng triển khai của Trang, 14/12/2026

## Ranh giới tích hợp
Dùng ExportJob/ExportLease/ExportRenderer/ExportStorage chung trên main đã ghép code
Quân, Mạnh, Phong. Trang sở hữu tiếp nhận, lưu job, queue và Worker; renderer và
MinioExportStorageAdapter giữ triển khai của Mạnh; Circuit Breaker/Retry MinIO giữ
cấu hình của Phong. GET trạng thái của Mạnh đọc cùng PostgreSQL repository, không
còn một repository in-memory song song. V9 không đụng V8 diagram_index của Quân.
Đây là quyết định triển khai để nhóm review, không phải xác nhận thay thành viên.

## Tiếp nhận và snapshot
POST /api/v1/diagrams/{id}/exports, JSON {"format":"json"}, hỗ trợ json/svg/png
bằng renderer thật. Yêu cầu tài khoản và DiagramAccess VIEW; share-token đơn lẻ
không tạo job. Đây là policy hiện tại cần nhóm xác nhận nếu muốn nới quyền.
Trả 202 {jobId,status:"PENDING"}, Location /api/v1/exports/{jobId} sau commit DB.
202 xác nhận lưu bền vững, không khẳng định Redis đã nhận hoặc file đã tạo.
Không render/upload trong request. Mỗi POST tạo job mới; chưa có Idempotency-Key.

TransactionRunner bọc kiểm tra ACL, đọc sơ đồ trên Primary và ghi snapshot/job/outbox
trong cùng transaction. Snapshot bất biến ở thời điểm tiếp nhận, giữ dữ liệu JSON,
version, title và capturedAt. Không đọc sơ đồ mới khi Worker bắt đầu. PostgreSQL
JSONB có thể thay thứ tự key, không thay ý nghĩa JSON. V9 có export_jobs,
export_snapshots, export_outbox. max_attempts được lưu riêng cho từng job.
GET export đọc trực tiếp Primary, tránh Replica lag; GET vẫn qua backend-query.
Snapshot và artifact chưa có chính sách dọn tự động; nhóm cần chốt retention/quota.

## Outbox và Redis Streams
Publisher chỉ bật trên backend-command. Claim một outbox row bằng SKIP LOCKED,
commit trước XADD; đánh dấu published sau XADD. Crash giữa hai bước có thể tạo
message trùng, được chặn bởi claim DB. Dispatch lease 5 giây. Reconciler mỗi 5 giây
đưa job PENDING/PROCESSING hết lease đã publish trên 30 giây trở lại outbox, bù cả
message bị mất ở broker. Không giữ transaction DB trong khi gọi Redis/MinIO.

Redis queue là service riêng với redis-cache, chỉ mạng private, AOF/volume và
noeviction theo cấu hình hạ tầng trước đó. Stream diagramio:queue:exports:v1,
group export-workers-v1; consumer name ngẫu nhiên mỗi tiến trình. Message chỉ có
schemaVersion, jobId, diagramId, snapshotRef, không JWT/share token/URL tải.
Kết nối queue riêng không thay RedisConnectionFactory phục vụ cache.
REDIS_QUEUE_PASSWORD_FILE trỏ file riêng 64 ký tự hex; không commit secret.

## Worker, lease và retry
export-worker dùng Primary, concurrency mặc định 2 **mỗi tiến trình**; scale thêm
Worker tăng tổng concurrency tương ứng. Lấy slot trước đọc message, không prefetch
vô hạn. Mặc định lease 15s, heartbeat 4s, reclaimIdle 20s, jobTimeout 60s,
maxAttempts 3 (gồm lần đầu). Command chỉ publish; Query không publish/consume.

DB row lock và giờ DB kiểm tra token + attempt + expiry cho claim/renew/complete/fail.
Không cho Worker cũ ghi kết quả sau reclaim. ACK rồi XDEL chỉ sau terminal DB;
ACK lỗi được reclaim và dọn sau. XCLAIM nhận message pending quá idle; không phải
XAUTOCLAIM. Claim lại job PROCESSING hết lease không đổi snapshot/startedAt.
Storage object key theo job/attempt của Mạnh tránh ghi đè artifact lượt khác.

StorageUnavailable/CB open/Bulkhead full: giữ pending để reclaim sau expiry; lỗi
render cố định: FAILED; hết budget: FAILED/ATTEMPTS_EXHAUSTED. Retry MinIO nội bộ
vẫn áp dụng, do đó tổng lần gọi storage có thể lớn hơn maxAttempts (số lượt job).
Queue không thêm retry annotation; outbox làm lần thử kế tiếp. Không thể bảo đảm
exactly-once external upload; semantic at-least-once + fenced kết quả trong DB.
Heartbeat dừng khi quá deadline, interrupt công việc; thư viện không phản ứng
interrupt có thể giữ slot tới khi trả về. Message sai schema/UUID vào stream :dead;
message có UUID hợp lệ nhưng thiếu DB job chưa có TTL/dọn tự động.

## Vận hành và đo
Bật EXPORT_ASYNC_ENABLED=true, Queue password qua Docker secret; Compose có
backend-command/backend-query/export-worker. Giữ edge/private internal, Gatekeeper,
limit_req, route Command/Query. Prometheus scrape Worker nội bộ; không mở actuator
ra Gateway. Metrics export.worker.active, export.jobs.pending, export.jobs.completed,
export.jobs.failed, export.worker.retryable, export.queue.errors, export.job.processing.

Test Java bằng JDK21 và Docker/Testcontainers: mvn test. Các test tích hợp dùng
PostgreSQL/Redis/MinIO riêng; không chạy vào DB người dùng.

Thực nghiệm: python scripts/performance/export/run_experiment.py --output <ngoài-repo> --image-tag <tag>
Script tạo project ngẫu nhiên trang-export-exp-..., secret/dữ liệu giả và chỉ dọn
volume project đó. Locust 100 user ảo dùng chung một tài khoản giả, mỗi người gửi một POST cùng lúc + 4 user đọc,
10s baseline đọc trước spike, tổng 90s, Worker concurrency 2, snapshot gần 1.9MB.
Để đo Queue, chỉ môi trường thử nâng application throttle lên 10000; production
Gatekeeper/rate limit không đổi. Nginx giữ limit_req cho nhóm /auth; luồng export không thuộc auth limiter. Lưu CSV, trace request, DB queue và Docker stats.
Đối chiếu đọc baseline với giai đoạn export trong cùng lượt; không có baseline
synchronous-export nên không suy ra mức tăng tốc trước/sau tuyệt đối.

Giới hạn phép đo: một máy Windows/Docker Desktop, một lượt, tải JSON; không thay
thế test PNG/SVG tải lớn hoặc benchmark máy production. Cần chốt ngưỡng p95/SLO,
retention, tổng retry MinIO và số Worker với Mạnh/Phong trước triển khai chung.

## Tối ưu tiếp nhận/poll (14/12/2026)
Export dùng DiagramAccess với lookup metadata chuyên biệt trên Primary: id, title,
version, is_public, owner_id; không đọc/parse nội dung JSON chỉ để kiểm quyền.
Lookup này không cache quyền và chỉ dùng cho POST export/GET trạng thái; các dịch vụ
cần nội dung sơ đồ vẫn dùng lookup đầy đủ cũ. Chưa thay policy VIEW/tài khoản.

Snapshot reference xác định theo diagramId + version, không theo jobId hay format.
PostgreSQL copy trực tiếp data/title/version vào export_snapshots lần đầu của revision;
các job cùng revision chia sẻ một bản bất biến. capturedAt là lúc chụp revision lần
đầu, createdAt của job là thời điểm tiếp nhận riêng. Không sửa nội dung snapshot cũ.
Không cần sửa V9 hoặc thêm migration: khóa chính snapshot_id sẵn có bảo đảm uniqueness;
snapshot random từ bản cũ vẫn đọc bình thường, không tự đổi hoặc xóa.

Trong transaction: khóa SHARE hàng diagram (ngăn sửa/xóa trong lúc chụp), kiểm version
và advisory transaction lock theo diagram để tránh nhiều request cùng copy JSON lớn.
Nếu version đổi giữa kiểm ACL và capture thì rollback toàn bộ, trả 409; client có thể
thử lại. Mọi chỉnh nội dung/quyền/metadata qua API phải tăng version như JPA hiện tại.
Phải giữ mọi tham chiếu job nếu sau này bổ sung retention cho snapshot dùng chung.

Mục tiêu giảm network/JSON parse và write amplification, không tăng DB pool/CPU,
không giảm số POST hoặc thay độ lớn dữ liệu/tần suất polling trong phép so sánh.

Bộ đo đã sửa: callback Locust chỉ buffer trace trong RAM, không ghi Windows bind
mount từng response. Trace/CSV nằm trong /tmp/results của container trong lúc chạy,
sau đó mới docker cp ra thư mục evidence; container được dọn theo tên project.
Số liệu cũ thu bằng writer trực tiếp trên ổ D không dùng làm đối chứng kết luận
server chậm. Chạy lại cả image trước và sau bằng cùng phiên bản script đo.
JWT parser được khởi tạo một lần, vẫn kiểm chữ ký/expiry theo clock hiện tại trong
mỗi request. Không cache danh tính hoặc bỏ xác thực. Test có concurrency và expiry
trên cùng instance để tránh dùng thời điểm khởi tạo làm thời điểm kiểm hạn.

Kết quả đối chứng và các điểm cần nhóm xác nhận: [Thực nghiệm 2](performance/experiment2/README.md).
