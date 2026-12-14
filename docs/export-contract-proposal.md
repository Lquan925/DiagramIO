> **Cập nhật triển khai 14/12/2026:** đã ghép `origin/main` 6bc8bac,
> dùng chung model/renderer/MinIO của main và lease của Trang. Đã bổ sung V9,
> PostgreSQL job/snapshot/outbox, POST và Redis Worker. Các câu “chưa triển khai”
> bên dưới mô tả bản đề xuất 13/12, được thay thế bởi [hợp đồng triển khai](async-export.md).
> Không suy diễn việc merge code thành xác nhận của từng thành viên.

# Hợp đồng export đề xuất - Trang

**Bản cập nhật lease/reclaim theo góp ý Phong, 13/12/2026.**
Đây vẫn là đề xuất; Mạnh/Phong cần xác nhận các quyết định còn mở, không tự coi đã duyệt.
Quân đã xác nhận dùng V9 cho export_jobs. CQRS/V8, Primary/Replica và filter ép đọc Primary
cho /api/v1/exports/** đã ghép vào Trang ở 012b6e6. Lần này không tạo migration hoặc endpoint.

## Phân công và phạm vi
Theo phân công: Trang làm Gateway/Gatekeeper, Queue, POST tạo export, Worker giới hạn
concurrency, trạng thái job, OpenAPI/test và thực nghiệm 2. Mạnh làm Port/Adapter render,
MinIO, API kết quả/Valet Key; Quân CQRS/Index Table/Replica; Phong resilience/monitoring.
Trang đề xuất sở hữu model/repository job và vòng đời xử lý; Mạnh dùng cùng nguồn dữ liệu
job khi cấp kết quả, tránh model/repository song song. Mạnh cần xác nhận ranh giới này.
Thay đổi hiện tại chỉ có domain/Port/test/hợp đồng: chưa có DB adapter, Redis consumer,
Worker, storage thật hoặc bean production. Không thay Gatekeeper/Compose và API chạy hiện tại.

## Model
ExportJob bất biến: jobId, diagramId, requestedBy (UUID tài khoản có thể null), format,
snapshotRef, status, createdAt, startedAt, finishedAt, artifact/failure và các trường mới:
- attemptCount: số lượt nhận xử lý, gồm lần đầu; PENDING=0, mỗi claim/reclaim thành công +1.
- leaseToken: UUID mới cho mỗi lượt claim, tạo nội bộ server.
- leaseUpdatedAt: lần claim/heartbeat gần nhất, chặn thao tác thời gian ngược.
- leaseExpiresAt: thời điểm hết quyền xử lý, phải lớn hơn leaseUpdatedAt.
ExportLease(token, attempt) là bằng chứng quyền; token lẫn attempt phải khớp. attempt là
fence tăng dần, chặn Worker cũ kể cả khi token vô tình bị dùng lại ở lượt khác.
Không đặt token lease trong message công khai hoặc log; nó là dữ liệu điều phối nội bộ.
requestedBy không tự cấp quyền. Không lưu JWT/password/raw share token/Pre-signed URL.

## Chuyển trạng thái và nhận lại job
| Tình trạng | Thao tác hợp lệ |
|---|---|
| PENDING | claim -> PROCESSING, attempt=1, cấp lease |
| PROCESSING, lease còn hạn | Chỉ owner hiện tại renew/complete/fail; Worker khác không claim |
| PROCESSING, lease hết hạn, còn budget | claim lại -> vẫn PROCESSING, attempt tăng, lease mới |
| PROCESSING, lease hết hạn, hết budget | claim/reaper ghi FAILED/ATTEMPTS_EXHAUSTED, không chạy thêm |
| COMPLETED/FAILED | Terminal, không claim/renew/ghi đè kết quả |

Điều kiện sống: now < leaseExpiresAt; tại đúng deadline lease đã hết hạn và được reclaim.
startedAt giữ thời điểm xử lý lần đầu, không đổi khi nhận lại; snapshotRef giữ nguyên.
Terminal xóa lease, giữ attemptCount và kết quả/mã lỗi. COMPLETE cần artifact, FAILED cần
mã lỗi an toàn, không exception SDK/stacktrace. Không cho PROCESSING quay về PENDING tùy ý.
Không còn API start/complete/fail không có lease. Model khôi phục từ DB cũng kiểm tra invariant.
maxAttempts gồm lần đầu, phải dương và là policy server, không lấy từ request người dùng.
Policy phải thống nhất giữa các Worker và ổn định cho job; khi làm V9 cần chốt lưu budget/policy
version theo job để tránh rollout đổi budget không nhất quán. Chưa chọn số mặc định production.
Nếu lượt cuối hoàn tất trước expiry thì vẫn COMPLETED; chỉ khi thất bại cuối hoặc hết lease
mà budget cạn mới FAILED. Không tăng attempt khi busy/missing/terminal/heartbeat/exhaustion.

## Repository là nơi bảo đảm nguyên tử
Port mới thay generic replace(expected, replacement) bằng:
- insert(PENDING): unique jobId, không ghi đè job cũ hoặc reset attempts.
- findById: không tự kiểm tra quyền caller.
- claim(jobId, freshToken, leaseDuration, maxAttempts): trả Optional job mới hoặc FAILED khi
  hết budget; empty nếu missing/terminal/lease đang sống. Phải xem status trước khi render.
- renew(jobId, ExportLease, duration): Optional state mới; không hồi sinh lease hết hạn.
- complete(jobId, ExportLease, artifact), fail(jobId, ExportLease, code): boolean; false nếu
  mất quyền, hết hạn, missing hoặc terminal. Không lưu kết quả khi false.
Các mutation dùng trạng thái mới nhất đã persist và kiểm tra status/token/attempt/expiry trong
cùng thao tác DB nguyên tử, trên Primary. Không SELECT rồi UPDATE không khóa. Dùng UPDATE
có điều kiện hoặc transaction + row lock, kiểm tra affected rows và trả về state thực tế.
Repository không nhận timestamp từ caller; adapter thật lấy giờ DB một lần trong mỗi thao tác
nguyên tử. Model nhận Instant để thuần Java; fake test có clock điều khiển riêng.
Không giữ transaction DB mở khi render/upload. Model bất biến và test synchronized map
không tự tạo bảo đảm phân tán; DB adapter còn phải thực thi và có integration/concurrency test.

## Heartbeat và Redis Streams
Worker gia hạn trước khi expiry; chỉ đúng owner còn sống được renew. Không rút ngắn deadline,
không tăng attempts. Khi mất lease: dừng/cancel việc nếu có thể, không complete/fail hoặc ACK
như thể đã xử lý xong. Không dựa vào object job cũ để persist kết quả; gọi mutation repository
để kiểm tra lease hiện hành tại lúc ghi.
XAUTOCLAIM chỉ chuyển pending entry Redis, không cấp quyền DB. Sau reclaim Redis phải claim
job DB. Nếu lease DB vẫn còn: không render, không đánh FAILED/ACK tùy tiện; chờ/backoff.
ACK chỉ sau khi trạng thái terminal đã bền vững hoặc trách nhiệm retry được bàn giao bền vững.
Nếu message giao lại cho job terminal, kiểm tra DB rồi mới ACK; không render lại. Job thiếu DB
cần xử lý retry/DLQ theo policy, không âm thầm bỏ mất. Idle threshold Redis, lease duration,
heartbeat, timeout render/upload và backoff phải chốt với Phong; chưa có giá trị production.
Job hết lease không tự chuyển trạng thái nếu không có consumer/reaper gọi claim. Worker/reaper
và quét các job kẹt/Redis PEL chưa được triển khai, nên không tuyên bố đã có recovery production.
attemptCount đếm lượt job, không đếm Retry bên trong adapter: tổng lần gọi ngoài có thể là
job attempts nhân adapter retries. Phong phải chốt retry budget toàn luồng, không retry 4xx/409
hoặc lỗi quyền/dữ liệu cố định. Retry/backoff/DLQ chưa được triển khai trong bước này.

## Render/storage: tránh Worker cũ ghi đè file mới
- ExportRenderer.render(snapshot, format) -> ExportContent, chưa đổi chữ ký.
- ExportStorage.store(jobId, ExportLease, content) -> ExportArtifact: chữ ký đề xuất mới,
  **Mạnh cần xác nhận trước khi làm adapter**.
- Object bất biến theo attempt, ví dụ exports/{jobId}/{attempt}/result.json; retry cùng attempt
  idempotent. Lượt khác không được ghi đè object của nhau. Chỉ current DB lease được publish
  artifact reference vào job. Token/attempt không phải quyền tải của client.
DB fencing không ngăn upload đang chạy của Worker cũ. Tách object key bảo vệ artifact mới;
object orphan cần dọn theo retention đã chốt sau khi chắc không còn job tham chiếu/lease sống.
Không upload tất cả attempt vào một mutable job-only key. Không tin fencing DB bảo vệ S3 tự động.
Artifact giữ objectKey opaque, contentType, sizeBytes, không URL. Bucket mapping do adapter quản lý;
API kết quả không tự lộ key. Content copy byte[] để bất biến, có chi phí RAM/CPU chưa benchmark.
Cần chốt output limit/streaming trước renderer thật; input 2 MB không bảo đảm PNG chỉ 2 MB.

## Snapshot, message và quyền
Đề xuất snapshot bất biến tại lúc tiếp nhận, chứa diagramId/version/title/DiagramData/capturedAt.
Cách chụp nguyên tử, lưu snapshot bền vững cùng job và retention còn chờ API/persistence.
Message không đổi: schemaVersion=1, jobId, diagramId, snapshotRef;
stream diagramio:queue:exports:v1, group export-workers-v1. Không đưa payload 2 MB vào queue.
Enum JSON/SVG/PNG chỉ là định dạng dự kiến, chưa tuyên bố renderer hỗ trợ. Mạnh cần chốt
định dạng đầu tiên, error translation và storage idempotency. API export/quyền chưa được thêm:
mọi service tương lai dùng DiagramAccess, cần chốt VIEW/EDIT/MANAGE, anonymous/share,
revocation/expiry khi đang xử lý, quyền xem trạng thái và tải file. OpenAPI giữ nguyên vì chưa có API.

## Dữ liệu và quyết định đã biết
Quân đã xác nhận V9 cho export_jobs; không chiếm V8. Filter ép /api/v1/exports/** đọc Primary
đã có trong nhánh Trang. Worker/reaper không đi qua HTTP filter: repository mutation và đọc
trạng thái cần nhất quán phải chọn Primary rõ ràng, không dựa vào filter hoặc vô tình readOnly.
Job/snapshot/outbox cần transaction bền vững ở bước API. Không ACK hay trả thành công giả
khi broker/DB lỗi. Redis Queue lỗi không phải cache miss, fallback Primary không publish queue.

## Cần nhóm xác nhận
| Người | Nội dung |
|---|---|
| Quân | V9/đường đọc job Primary đã chốt; kiểm tra transaction adapter job khi triển khai |
| Mạnh | Port storage mới nhận lease; keys theo attempt; dữ liệu job/snapshot; định dạng; quyền và cleanup orphan |
| Phong | lease duration/heartbeat/reclaim idle; maxAttempts/policy version; tổng retry; timeout; metrics/reaper/DLQ |

## Kiểm thử và trạng thái
Có unit test lifecycle, expiry đúng biên, heartbeat, budget, terminal, proof sai/cũ,
token tái sử dụng vẫn bị attempt fence chặn, claim/reclaim đồng thời chỉ một winner,
late upload không thay artifact hiện tại trên fake storage và ArchitectureTest.
Repository giả chỉ ở test, synchronized trong một JVM; chưa kiểm chứng UPDATE/lock/clock
trong PostgreSQL, Redis/Worker/MinIO hay failover. Các test không phải benchmark hiệu năng.
**Hoàn thành cập nhật model/Port/test độc lập theo góp ý Phong; chờ xác nhận và adapter thật.**
