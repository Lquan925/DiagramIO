# Thực nghiệm 2 — Async Export, Trang, 14/12/2026

## Trạng thái bàn giao
Đã triển khai và kiểm thử tích hợp: V9 PostgreSQL job/snapshot/outbox, POST 202,
Redis Streams Worker, bounded concurrency/lease/heartbeat/reclaim, renderer/MinIO
thật và routing Gatekeeper Command/Query. Toàn bộ 882 Java test PASS, không skipped.

**Chưa chốt nghiệm thu hiệu năng thay nhóm.** Các kết quả dưới đây là bằng chứng
để Quân/Mạnh/Phong xem và xác nhận SLO/policy; không suy diễn thành đồng ý của nhóm.

## Cấu hình và phương pháp
Một cặp đo local Windows/Docker Desktop 29.7.2, JDK21, PostgreSQL 15 Primary/Replica,
Command/Query, Redis queue/cache, MinIO; giới hạn container theo Compose, Worker 2,
attempt budget 3. JSON sơ đồ 1.900.045 byte. 100 Locust user ảo cùng một tài khoản,
mỗi user một POST vào cùng diagram/revision; 4 reader listing (wait 0,2s), poll 0,5s.
10s đọc nền, spike phát 100 POST trong dưới 100ms, tổng lượt 90s.
Chỉ project thử nâng application throttle lên 10000; production policy không đổi.

Hai bản dùng cùng recorder đã sửa: buffer trace trong RAM, flush sau load vào
filesystem container; CSV cũng ghi nội bộ, rồi docker cp ra host. Recorder cũ ghi
Windows bind mount trên mỗi response làm nghẽn load generator; các số 13,81s POST
và 2,07s listing trong báo cáo cũ không dùng để quy toàn bộ độ trễ cho server.
Profile JFR/microbenchmark riêng không dùng làm số latency đối chứng.

## Kết quả
| Chỉ số | Trước tối ưu | Sau tối ưu |
|---|---:|---:|
| POST p95, 100 request | 10.841,37 ms | 2.071,01 ms |
| Listing p95, cùng cửa sổ 20s | 99,09 ms | 106,28 ms |
| Listing p95, tới job cuối hoàn tất | 99,30 ms | 207,56 ms |
| Poll trạng thái p95, tới job cuối | 158,78 ms | 470,57 ms |
| Hoàn tất toàn bộ 100 job | 19,33 s | 8,92 s |
| Snapshot bảng + index/TOAST | 188,41 MiB (100 bản) | 1,95 MiB (1 bản) |

Cả hai lượt: 100/100 job COMPLETED, không request lỗi; PROCESSING lấy mẫu tối đa 2.
Redis dừng vẫn nhận 202 qua outbox, khởi động lại rồi job hoàn tất; download MinIO
khớp diagramId/data. CSV số liệu chưa làm tròn: [before-after.csv](before-after.csv).

POST p95 giảm khoảng 81%, snapshot storage giảm khoảng 99% cho cùng revision.
**API đọc chưa cải thiện đồng đều:** đợt xử lý ngắn vẫn tăng latency, nhất là poll.
Hai cửa sổ tới job cuối dài khác nhau, vì bản mới nhận job nhanh và xong sớm hơn;
giữ cả cửa sổ cố định 20s để so sánh. Chưa tuyên bố đạt mục tiêu mọi API đọc không
bị tăng độ trễ. Chưa có SLO nhóm chốt, CI không thay thế benchmark hiệu năng.

## Những điểm cần nhóm xác nhận
- Quân: xác nhận V9 và export status đọc Primary phù hợp CQRS/Replica; mọi thay đổi
  nội dung/metadata tăng version để snapshot theo revision vẫn bất biến.
- Mạnh: xác nhận job repository dùng chung; renderer/MinIO hiện tại tương thích;
  capturedAt của snapshot chung là lần chụp revision đầu; đề xuất retention/quota
  phải xét mọi job cùng tham chiếu, không xóa snapshot riêng theo từng job.
- Phong: chốt tổng retry MinIO + maxAttempts job, số Worker và ngưỡng SLO p95/metrics;
  xem đợt poll tăng latency trước khi nghiệm thu thực nghiệm 2.

Policy hiện tại: tài khoản + DiagramAccess VIEW khi POST; GET luôn kiểm quyền hiện
tại trên Primary, không cache ACL. Thông số lease/recovery xem [async-export](../../async-export.md).

## Chạy lại và giới hạn
Build image rồi chạy:
```powershell
python scripts/performance/export/run_experiment.py --output D:/Trang/experiment2-new --image-tag <tag>
```
Output phải ngoài repo. Script tạo secret/dữ liệu giả trong project tên ngẫu nhiên;
chỉ dọn volume project đó. Dùng cùng script/config khi đo hai image trước/sau.

Đây là một cặp đo, JSON gần 2MB cùng revision, không đại diện 100 sơ đồ/revision
khác nhau hoặc PNG/SVG. Chưa đo power-loss broker/kill Worker thật trong benchmark;
reclaim/fencing có test DB riêng. Chưa có cleanup/quota/Idempotency-Key. Cần thêm
các lượt lặp và ngưỡng định lượng trước khi chốt SLO.

PDF và trace/CPU/RAM/JFR đầy đủ được lưu ngoài Git tại D:/Trang; không đưa secret,
JWT hoặc URL ký tạm lên repo. Báo cáo PDF: Bao-cao-Async-Export-Trang-20261214.pdf.
