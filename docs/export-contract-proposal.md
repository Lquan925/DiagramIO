# Hợp đồng export đề xuất - Trang

**Đề xuất của Trang — chờ Quân/Mạnh/Phong xác nhận.**

## Phạm vi và nguồn yêu cầu
Phân công giai đoạn cuối giao Trang API Gateway/Gatekeeper, Queue, POST export,
Worker giới hạn concurrency, trạng thái PENDING → PROCESSING → COMPLETED/FAILED,
OpenAPI, test và thực nghiệm 2. Mạnh phụ trách Port/Adapter render/MinIO, API kết quả
và Valet Key; Quân CQRS/Index Table/Replica; Phong resilience và monitoring.
Các lựa chọn dưới đây là đề xuất thiết kế, không phải quyết định đã được nhóm duyệt.
Không có endpoint, migration, bean, adapter thật hay thay đổi API chạy hiện tại.

## Ranh giới đề xuất
- Trang sở hữu job/lifecycle/repository, tiếp nhận và điều phối Queue/Worker.
- Mạnh xác nhận hoặc điều chỉnh Port render/storage, triển khai adapter và API kết quả.
- Dùng một nguồn job bền vững. API kết quả đọc cùng repository, không tạo model song song.
- Quân thống nhất migration và đọc job ngay sau ghi. V8 được dành theo phân công cho Quân;
  chưa chọn số migration job và không tạo migration trong thay đổi này.
- Phong chốt timeout/retry/Bulkhead, phân loại lỗi tạm thời và tổng số lần thử.

## Model và trạng thái
ExportJob chứa jobId, diagramId, requestedBy (UUID tài khoản có thể null trong đề xuất),
format, snapshotRef, trạng thái, createdAt/startedAt/finishedAt, artifact hoặc failure.
requestedBy không đủ để phân quyền và không dùng làm bằng chứng quyền cho share caller.
Không lưu JWT, password, raw share token hoặc URL ký sẵn. Chính sách anonymous/share
và dữ liệu định danh bổ sung phải chốt trước khi bật API.

Job bất biến: start chỉ từ PENDING; complete/fail chỉ từ PROCESSING. COMPLETED bắt buộc
artifact, FAILED bắt buộc mã lỗi an toàn, timestamp có thứ tự. Terminal không bị ghi đè.
Mô hình chưa cho requeue PROCESSING → PENDING: retry giữ PROCESSING, nhưng lease/fencing,
đếm lần thử và khôi phục vẫn chưa thiết kế xong; không coi đây là Worker hoàn chỉnh.
Failure chỉ có mã chung, không chứa SDK message/stacktrace. Phân loại retry là việc còn mở.

## Snapshot và message
Đề xuất chụp dữ liệu bất biến lúc tiếp nhận; snapshotId là snapshotRef trong queue.
ExportSnapshot chứa diagramId, version, title, DiagramData và capturedAt.
DiagramData được tái sử dụng, không thêm đường bỏ qua validation. Cách đọc nguyên tử
metadata/data và lưu snapshot bền vững cùng job chờ bước API/persistence.
Cách lưu, dung lượng, retention, thời hạn khi queue bị backlog và xóa sơ đồ chưa chốt.
Message giữ hợp đồng hạ tầng: schemaVersion=1, jobId, diagramId, snapshotRef.
Stream diagramio:queue:exports:v1; group export-workers-v1. Không mang payload 2 MB.

## Port đề xuất
- ExportRenderer.render(snapshot, format) → ExportContent.
- ExportStorage.store(jobId, content) → ExportArtifact. Cùng jobId phải đến cùng logical
  artifact; adapter thật phải bảo đảm idempotency, không suy ra từ interface.
- ExportJobRepository.insert, findById, replace(expected, replacement). replace phải atomic
  compare-and-set ở adapter thật; chưa bảo đảm lease/fencing/outbox và chưa có implementation.
- ExportContent copy byte[] khi tạo và đọc để tránh sửa dữ liệu; đây là đề xuất cho file nhỏ.
  Snapshot tối đa 2 MB không bảo đảm PNG/SVG chỉ 2 MB. Phải chốt giới hạn output hoặc streaming
  trước khi chạy renderer thật để kiểm soát RAM. Không benchmark fake làm hiệu năng production.
- ExportArtifact giữ objectKey opaque, contentType, sizeBytes; không URL ký sẵn. Bucket/location
  mapping do adapter quản lý; public API không tự lộ objectKey. Không dùng URI SDK.

## Định dạng và quyền còn mở
Enum JSON/SVG/PNG chỉ biểu diễn đề xuất, không công bố renderer đã hỗ trợ.
Chưa chọn mặc định hoặc định dạng đầu tiên. Render exception translation, timeout, retryability
và storage error contract cần Mạnh/Phong xác nhận trước khi nối Worker.
Mọi kiểm tra quyền tương lai đi qua DiagramAccess; chưa chọn VIEW/EDIT/MANAGE cho export.
API chưa được thêm nên OpenAPI hiện tại giữ nguyên. Cần chốt quyền tạo job, xem trạng thái,
tải artifact, caller share không tài khoản, share revoke/expire, chuyển private hoặc xóa sơ đồ
trong thời gian chờ/chạy, và có kiểm tra lại quyền khi tải hay không.

## Nhất quán, Queue và trách nhiệm tiếp theo
Không có publish/outbox trong thay đổi này. Bước API phải bảo đảm job/snapshot/event được
lưu bền cùng transaction thích hợp; broker lỗi không được làm mất job đã tiếp nhận.
Queue at-least-once; CAS model không thay thế khóa phân tán/lease/fencing. Worker cần ACK
sau kết quả bền vững, reclaim có lease đúng, giới hạn concurrency theo mỗi instance và tổng.
Redis Queue lỗi khác cache miss, fallback đọc Primary không đồng nghĩa đã publish.

## Câu hỏi bàn giao
| Người | Quyết định cần xác nhận |
|---|---|
| Quân | Migration job số nào; job đọc từ đâu ngay sau ghi; snapshot nhất quán thế nào? |
| Mạnh | Có dùng các Port đề xuất không; snapshot format; renderer nào có thật; output size/streaming; object key; job đọc chung; quyền kết quả? |
| Phong | Tổng retry budget; lỗi retryable; timeout; lease/reclaim; metrics; ai bọc mỗi adapter? |

## Kiểm tra và trạng thái
Test độc lập: vòng đời hợp lệ/bị từ chối, terminal, timestamps, snapshot/bytes bất biến,
fake renderer/storage test-only và lỗi giả không tự chuyển hoàn tất. ArchitectureTest bảo vệ tầng.
Chưa test DB/Redis/MinIO/render thật, concurrency repository hay quyền endpoint vì chưa có code đó.
**Trạng thái: hoàn thành chuẩn bị độc lập, chờ nhóm xác nhận hợp đồng; không chốt Mốc 2 chung.**
