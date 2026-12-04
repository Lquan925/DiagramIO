# Báo cáo tối ưu truy vấn danh sách sơ đồ — Quân

Tài liệu tổng hợp phần truy vấn, danh sách sơ đồ và database theo phân công ở Thẻ 1. Kết quả gồm kiểm chứng SQL, benchmark JDBC và phép đo HTTP trước/sau khi bổ sung index V6.

Báo cáo HTTP nguồn: [Quân report sau giai đoạn 1](https://docs.google.com/document/d/1LEMy8zV2-P4bCqx-eO0oMtmFwNHOmo7n9tfMi-c7Udw/edit?tab=t.ii5zfhjai0sj). Các số liệu HTTP dưới đây được chép từ báo cáo này; CSV/HTML gốc của lượt chạy Kaggle chưa nằm trong thư mục hiện tại.

Notebook trong thư mục này: [DiagramIO_Quan_Listing_Benchmark.ipynb](DiagramIO_Quan_Listing_Benchmark.ipynb). Đây là bản sao notebook nguồn trong repository, hiện chưa có output thực thi. Khi tải notebook đã chạy từ Kaggle, thay tệp này bằng bản có lưu output và bổ sung ZIP kết quả vào cùng thư mục. Notebook cần Input `kaggle_sources.zip` được mô tả trong hướng dẫn chạy.

## 1. Các thay đổi đã hoàn thành

| Hạng mục | Kết quả triển khai |
|---|---|
| Danh sách cá nhân và công khai | Chỉ chọn 9 cột metadata, không đọc JSON `data` |
| Phân trang và đếm tổng | Một SQL trả cả dữ liệu trang và tổng số; trang rỗng vẫn giữ đúng tổng |
| Thứ tự kết quả | `updated_at DESC, id DESC`, có ID để phân định khi trùng thời gian |
| Bộ lọc | Lọc theo owner, loại sơ đồ và tìm chuỗi con trong tên không phân biệt hoa/thường |
| Ký tự đặc biệt trong tìm kiếm | `%`, `_` và `!` được xử lý như ký tự thông thường bằng escape và bind parameter |
| Index | Bổ sung index theo owner, owner + loại, danh sách công khai, tên sơ đồ và `diagram_shares.diagram_id` |
| Migration | V6 bổ sung index và thay index owner đơn; có test nâng V5 → V6 giữ dữ liệu hiện có |

Phân trang vẫn sử dụng `LIMIT/OFFSET`. Thay đổi giảm chi phí xử lý mỗi trang; client vẫn cần gọi từng trang để lấy toàn bộ danh sách.

Mã nguồn và migration:

- [DiagramRepositoryAdapter.java](../../src/main/java/com/diagramio/infrastructure/diagram/DiagramRepositoryAdapter.java)
- [V6__optimize_diagram_listing.sql](../../src/main/resources/db/migration/V6__optimize_diagram_listing.sql)

## 2. Phân biệt hai phép so sánh

| Phép đo | Trước | Sau | Ý nghĩa |
|---|---|---|---|
| JDBC: cách truy vấn cũ và hiện tại | `old_actual`, baseline cũ được dựng lại | `optimized` | So sánh cách tải entity và gọi truy vấn phụ với truy vấn metadata một SQL có index V6 |
| JDBC: tác dụng index | `current_unindexed` | `optimized` | Giữ cùng truy vấn một SQL, so sánh trước/sau V6 |
| HTTP trên Kaggle | Commit `88fed65` | Commit `41ab062` | Hai commit đều đã dùng metadata một SQL; đánh giá tác dụng index V6 ở tầng HTTP |

Kết quả HTTP không tách riêng hiệu quả của việc bỏ `data` hoặc gộp truy vấn, vì cả hai commit đo HTTP đã có những thay đổi này.

## 3. Số câu SQL và dữ liệu tải về

Trong benchmark JDBC, một chuỗi lấy trang theo baseline dựng lại dùng 4 câu SQL ở các kịch bản có kết quả như `owner` và `public`: truy vấn trang, đếm tổng, lấy trang phụ và đếm lại. Kịch bản `owner_no_match` của baseline dùng 2 câu SQL. Truy vấn hiện tại dùng 1 câu SQL cho cả danh sách và tổng số, kể cả trang rỗng hoặc không có kết quả.

| Kịch bản | SQL baseline dựng lại → hiện tại | Dung lượng văn bản JDBC trước → sau |
|---|---:|---:|
| Danh sách cá nhân, trang đầu | 4 → 1 | 175.802 → 2.749 byte |
| Danh sách công khai, trang đầu | 4 → 1 | 175.844 → 2.750 byte |
| Cá nhân, tìm kiếm không có kết quả | 2 → 1 | 0 → 1 byte |

Dung lượng trên là tổng độ dài UTF-8 của các giá trị cột đọc qua JDBC, không phải kích thước response HTTP hoặc dung lượng truyền trên mạng. Dòng không có kết quả của truy vấn mới vẫn trả giá trị tổng số bằng 0.

Số SQL ở đây áp dụng cho thao tác lấy danh sách tại tầng repository. Benchmark JDBC không đo toàn bộ SQL phát sinh bởi xác thực hoặc các tầng khác của một request HTTP.

## 4. Kết quả JDBC và lựa chọn index

Môi trường đã ghi nhận: Windows 11, JDK 21.0.8, PostgreSQL 16.4; 100.000 sơ đồ, 100.000 link chia sẻ, page size 20; 10 lượt warm-up và 30 mẫu mỗi kịch bản. Phép đo dùng một connection tuần tự với cache database đã nóng.

Bảng sau giữ cùng truy vấn hiện tại một SQL, so sánh `current_unindexed` → `optimized`:

| Kịch bản | Median trước → sau (ms) | p95 trước → sau (ms) |
|---|---:|---:|
| Danh sách cá nhân | 7,084 → 1,456 | 8,110 → 1,573 |
| Lọc loại | 6,523 → 1,220 | 7,216 → 1,353 |
| Tìm tên | 5,796 → 1,396 | 6,201 → 1,587 |
| Danh sách công khai | 13,201 → 0,789 | 14,206 → 1,021 |
| Cá nhân, offset 10.000 | 8,598 → 2,617 | 9,932 → 2,892 |
| Cá nhân, trang vượt dữ liệu | 8,173 → 8,411 | 9,450 → 9,447 |
| Tra link theo diagram ID | 3,906 → 0,250 | 4,359 → 0,450 |

`EXPLAIN (ANALYZE, BUFFERS, SETTINGS)` ghi nhận tìm tên sử dụng GIN `idx_diagrams_title_upper_trgm`, hỗ trợ lựa chọn `pg_trgm` cho tìm chuỗi con trên `UPPER(title)`. Tra link theo diagram ID chuyển từ sequential scan sang bitmap index scan. Các index tổng hợp khớp điều kiện owner/loại và thứ tự cập nhật; index public chỉ chứa sơ đồ công khai.

Median của trang cá nhân vượt dữ liệu chưa cải thiện trong lượt đo này. `OFFSET` lớn vẫn có chi phí đi qua dữ liệu; một SQL không đồng nghĩa chỉ quét dữ liệu một lần.

Minh chứng JDBC:

- [Kết quả tổng hợp](../../docs/performance/results.csv)
- [Từng mẫu đo](../../docs/performance/raw_samples.csv)
- [Kế hoạch thực thi](../../docs/performance/explain-plans.txt)
- [Môi trường và phương pháp](../../docs/performance/environment.txt)

Chỉ số `jdbc_sequences_per_second` trong CSV là tốc độ thực hiện chuỗi JDBC tuần tự, không phải RPS HTTP với tải đồng thời.

## 5. Kết quả HTTP trên Kaggle

Ứng dụng Java 21, PostgreSQL và Locust chạy trực tiếp trên cùng Kaggle Notebook CPU. Hai phiên bản chạy lần lượt với database riêng và cùng dữ liệu seed: 100.000 sơ đồ thuộc 100 tài khoản, trong đó 10.000 sơ đồ công khai; tài khoản đo sở hữu 20.000 sơ đồ. Mỗi sơ đồ có JSON tổng hợp với trường label khoảng 8 KiB.

Cache ứng dụng và nén response được tắt. Hai bản giữ cùng cấu hình JVM và connection pool. Báo cáo nguồn chưa ghi cụ thể CPU/RAM, phiên bản PostgreSQL/Locust và giá trị heap/pool của lượt chạy.

Kịch bản đã báo cáo là `owner`, gọi `GET /api/v1/diagrams?page=0&size=20`. Đăng nhập trước lượt đo. Mỗi user gửi request tiếp theo sau khi nhận response, không có thời gian nghỉ. Mỗi lượt warm-up 60 giây, thời lượng đo cấu hình 180 giây; thống kê reset sau khi tạo đủ users nên khoảng đo thực tế ngắn hơn 180 giây.

| Users | Phiên bản | Tổng request | RPS | p50 (ms) | p95 (ms) | p99 (ms) | Lỗi |
|---:|---|---:|---:|---:|---:|---:|---:|
| 10 | Before — `88fed65` | 23.106 | 129,22 | 74 | 100 | 120 | 0% |
| 10 | After — `41ab062` | 79.461 | 444,39 | 19 | 27 | 33 | 0% |
| 100 | Before — `88fed65` | 22.120 | 129,40 | 760 | 1.500 | 1.600 | 0% |
| 100 | After — `41ab062` | 72.333 | 426,21 | 160 | 260 | 300 | 0% |

| Chỉ số cải thiện | 10 users | 100 users |
|---|---:|---:|
| Thông lượng sau/trước | 3,44 lần | 3,29 lần |
| Tăng RPS | 243,90% | 229,37% |
| Giảm p50 | 74,32% | 78,95% |
| Giảm p95 | 73,00% | 82,67% |
| Giảm p99 | 72,50% | 81,25% |

Tăng RPS = `(RPS sau - RPS trước) / RPS trước × 100%`. Giảm độ trễ = `(trước - sau) / trước × 100%`. Tỷ lệ trên tính từ các giá trị đã làm tròn trong bảng.

Locust kiểm tra mã HTTP, tổng số, thông tin phân trang, quyền sở hữu, thứ tự và việc không chứa `data`. Response sai điều kiện được tính là lỗi. Kết quả 0% lỗi chỉ áp dụng cho lượt đo và các điều kiện đã kiểm tra.

Thông lượng thay đổi ít khi tăng từ 10 lên 100 users, trong khi độ trễ tăng. Đây là dấu hiệu cần đo thêm CPU, connection pool và database để xác định điểm nghẽn. Báo cáo hiện có một lượt cho mỗi cấu hình; chưa đủ để xác định thông lượng tối đa hoặc mức dao động giữa các lần chạy. Kết quả HTTP này chưa bao gồm `public`, bộ lọc, tìm kiếm và trang sâu.

## 6. Kiểm thử tính đúng đắn

Các test liên quan kiểm tra owner isolation, lọc loại, tìm kiếm không phân biệt hoa/thường, ký tự đặc biệt, thứ tự khi trùng timestamp, phân trang, tổng số khi trang rỗng và việc truy vấn danh sách không phụ thuộc JSON `data`. Test chi tiết xác nhận nội dung vẫn được tải khi đọc một sơ đồ.

Test migration kiểm tra nâng V5 → V6, giữ nguyên dữ liệu sơ đồ/link/snapshot/token, tính hợp lệ của index, checksum Flyway và xóa cascade.

Theo [báo cáo kiểm chứng ngày 30/11/2026](../../docs/performance/validation.txt), các suite liên quan đều đạt trên PostgreSQL thật, không bị skip. Toàn bộ dự án chạy 636 test: 633 đạt, 3 thất bại, 0 lỗi thực thi, 0 skip. Ba thất bại auth/cache đã được tái hiện trên bản nền và được mô tả trong file kiểm chứng. Đây là kết quả đã lưu của lần chạy đó.

Lệnh chạy lại các suite liên quan, từ thư mục gốc repository, với JDK 21 và Docker đang hoạt động:

```shell
./mvnw -Dtest=DiagramListingMigrationTest,DiagramPaginationIntegrationTest,DiagramControllerTest,DiagramServiceTest,DiagramE2eTest,ArchitectureTest test
```

## 7. Bàn giao minh chứng Kaggle

Tên tệp đề xuất khi tải kết quả về:

| Tệp | Nội dung cần lưu |
|---|---|
| `DiagramIO_Quan_Listing_Benchmark.ipynb` | Notebook của lượt chạy, có lưu output |
| `DiagramIO_Quan_Benchmark_Results.zip` | README này, CSV/HTML Locust, failure CSV, history CSV nếu có và thông tin môi trường |

Giữ nguyên số liệu gốc. Nếu đổi tên tệp, dùng mẫu thể hiện phiên bản, kịch bản, mức tải và lần đo, ví dụ `before_owner_10users_run1_stats.csv` và `after_owner_10users_run1_stats.csv`. Chưa gắn nhãn `run2` hoặc `run3` khi chưa có lượt đo tương ứng.

Hướng dẫn và notebook nguồn trong repository nằm ở [scripts/performance/http](../../scripts/performance/http/README.md). Khi bàn giao cần bổ sung file output Kaggle thực tế và liên kết chúng từ báo cáo nguồn.

## 8. Phần còn cần phối hợp để chốt Thẻ 1

Phần code và kết quả truy vấn danh sách của Quân đã có minh chứng trong repository và báo cáo HTTP. Các việc còn lại để hoàn thiện hồ sơ:

- Đính kèm notebook đã chạy và CSV/HTML gốc cho bốn lượt HTTP đã báo cáo; bổ sung cấu hình máy và phiên bản công cụ.
- Tổng hợp số SQL và độ trễ từ các thành viên theo cùng đơn vị đo. Giữ riêng số liệu JDBC, HTTP và cache; ghi rõ số lượt và điều kiện của từng phép đo.

| Phạm vi truy vấn | Phụ trách | Minh chứng hiện có trong tài liệu này | Cần bổ sung vào tổng hợp nhóm |
|---|---|---|---|
| Danh sách sơ đồ, lọc, tìm kiếm, tra link | Quân | SQL, JDBC, EXPLAIN, test; HTTP cho owner | Output Kaggle gốc |
| Đọc sơ đồ và tra sharing token qua cache | Mạnh | Xem phần cache trong README gốc của dự án | Dẫn số SQL, độ trễ và điều kiện benchmark từ báo cáo của Mạnh |
| Danh sách lịch sử phiên bản | Trang | Chưa đưa số liệu vào tài liệu này | Dẫn kết quả truy vấn metadata/phân trang và benchmark của Trang |

Để tăng độ tin cậy của đánh giá hiệu năng, có thể chạy lặp ít nhất ba lượt mỗi cấu hình và mở rộng HTTP sang public, lọc loại, tìm tên, trang sâu và trang rỗng. Ghi lại cả các kịch bản không cải thiện và các lượt có lỗi.
