# Ghép Quân vào Trang - 13/12/2026

Nguồn: origin/Quan_branch 9471e1b; nền Trang 0028e29. Merge --no-commit --no-ff,
chưa tạo commit và chưa push. Mục đích: ghép Primary/Replica cho Mốc 1, CQRS/V8
cho Mốc 2, bật routing Gateway cho phần tích hợp Mốc 3. Không chốt toàn bộ các mốc.

## Quyết định ghép
- Nhận code CQRS diagram/version, V8 diagram_index, routing DataSource, read consistency
  filter, Spring command/query profile và scripts replication của Quân.
- Compose giữ Redis Queue, secret, quota, healthcheck và volume redis_queue_data của Trang.
- nginx.conf dùng routing đã test của Trang: GET/HEAD → Query; write/OPTIONS → Command;
  method khác trên API 405. Giữ Gatekeeper/rate limit/headers/TLS/body cap/share log.
- Giữ nginx-cqrs.conf và mọi file chưa commit trước đó nguyên byte. File riêng này hiện
  giống cấu hình nginx.conf tích hợp; Compose mặc định đã chuyển sang backend-command/query.
  Hướng dẫn cũ về chưa bật cấu hình là lịch sử; dùng tài liệu này cho checkout tích hợp.
- Fixtures Gatekeeper/rate-limit/log đổi alias theo tên service mới; fixtures Compose dùng
  thêm mật khẩu replication giả. Không đọc private env thật.
- .gitattributes thống nhất *.sh LF để scripts Redis/PostgreSQL chạy trong container.

## Dữ liệu: không chạy up mặc định trên stack cũ ngay
Compose mới có postgres_primary_data/postgres_replica_data khác postgres_data cũ.
Volume postgres_data vẫn được khai báo và giữ nguyên, không tự copy/mount sang Primary.
Không down -v, không prune, không reset, không đổi tên/xóa volume cũ. Test chỉ dùng project
và volume ngẫu nhiên, không khởi động stack người dùng.
Trước chuyển môi trường thật: kiểm kê container/volume, backup PostgreSQL bằng pg_dump,
lập kế hoạch restore sang Primary mới, kiểm tra schema/V8 và đối chiếu dữ liệu rồi mới
đổi ứng dụng. Cần kiểm thử read-after-write và bật replication với dữ liệu đã có; init-primary.sh
chỉ chạy khi PGDATA mới, không tự cấu hình replication cho cluster cũ.
Không dùng postgres_data cũ trực tiếp làm Replica; không trỏ PGDATA script bootstrap vào
volume người dùng. Bước chuyển dữ liệu thật chưa được thực hiện trong lần ghép này.

## Kiểm tra và giới hạn
Bằng chứng D:/Trang/Integration-Quan-Trang-20261213. Maven trên máy dùng JDK25,
release21; chạy -Dnet.bytebuddy.experimental=true để Mockito/Byte Buddy hỗ trợ JDK máy.
Tùy chọn chỉ dùng ở lệnh test, không sửa pom. Production vẫn Java21 theo Dockerfile.
Có test Java domain/controller/routing/filter/V8 và hạ tầng fixture Docker; không benchmark.
Full Spring Command/Query + Nginx + Primary/Replica end-to-end deployment với dữ liệu thật
chưa chạy. Replica streaming được kiểm tra độc lập bằng Compose ghép với volume test.
Redis Queue không có client/Worker thật; API export chưa tồn tại và V9 chưa được tạo.
MinIO/Valet Key/Distributed Cache của Mạnh và monitoring/resilience của Phong chưa ghép.

## Các bước tiếp theo
1. Review merge diff và chạy lại lệnh test phù hợp trước khi commit; giữ file riêng người dùng.
2. Xác nhận hợp đồng export với nhóm, dùng V9 theo thống nhất.
3. API/job/Worker và Port adapter thật, rồi test end-to-end, TLS, metrics và thực nghiệm 2.
4. Chốt Mốc 1 toàn nhóm chỉ khi MinIO, monitoring và Compose chung đều đã tích hợp/kiểm tra.

Full suite Windows/JDK25 gặp HttpClient loopback cả khi ép IPv4. Bài kiểm tra cuối chạy
trên source snapshot ngoài repo với image maven:3.9-eclipse-temurin-21 và DB riêng.
Kết quả cuối xem maven-java21.log, không suy ra PASS từ các lượt Windows lỗi.
