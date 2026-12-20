# DiagramIO · Cải tiến kiến trúc và kết quả kiểm tải

DiagramIO là backend cho ứng dụng lưu trữ, chia sẻ và khôi phục sơ đồ UML/ERD. Ở pha 2, nhóm giảm lượng dữ liệu phải đọc, tách xử lý đọc và ghi, bổ sung xuất tệp bất đồng bộ và bảo vệ các API khi một dịch vụ gặp sự cố.

**Với 400 người dùng đồng thời, bản cải tiến xử lý 590,82 yêu cầu/giây, gấp 2,18 lần bản gốc.** Độ trễ p95 giảm từ 2.600 xuống 1.800 ms. Trong sáu mức đã thử, mức cao nhất đạt tiêu chí về độ trễ và tỷ lệ lỗi tăng từ **200 lên 400 người dùng**.

[Thành viên](#đóng-góp-của-từng-thành-viên) · [Kiểm tải](#kết-quả-kiểm-tải) · [Kết quả từng người](#các-cải-tiến-và-kết-quả-đo-riêng) · [Báo cáo nhóm](#nguồn-đối-chiếu) · [Chạy thử](#chạy-thử) · [OpenAPI](docs/openapi.yaml)

## Đóng góp của từng thành viên

| Thành viên (PDF) | Phần việc chính | Kết quả tiêu biểu trong thử nghiệm riêng |
|---|---|---|
| [**Lê Hồng Quân**](output/pdf/Le-Hong-Quan-DiagramIO-v2.pdf)<br>[Xem đóng góp](#lê-hồng-quân) | Tối ưu SQL, chỉ mục V6, bảng tra cứu V8, tách đọc và ghi theo CQRS | Trang đầu 20 sơ đồ dùng **4 → 1 câu SQL**. Trung vị JDBC giảm **6,802 → 1,357 ms**. |
| [**Trần Đức Mạnh**](output/pdf/bao-cao-chuan-tran-duc-manh%20%281%29.pdf)<br>[Xem đóng góp](#trần-đức-mạnh) | Liên kết chia sẻ, cache Caffeine và Redis, dựng tệp và tải từ MinIO | Hai instance đọc 100 lượt xen 3 lần ghi, số câu SQL giảm **143 → 9**. |
| [**Nguyễn Thùy Trang**](output/pdf/00_Bao_cao_tong_hop_Trang.pdf)<br>[Xem đóng góp](#nguyễn-thùy-trang) | Lịch sử phiên bản, khôi phục, Gzip, Nginx, hàng đợi và worker xuất tệp | Khi trả đủ 500 mục lịch sử cho 100 người dùng, p95 giảm **58.576,76 → 846,06 ms**. |
| [**Phạm Tuấn Phong**](output/pdf/Bao-cao-Tong-hop-TuanPhong-Kaggle.pdf)<br>[Xem đóng góp](#phạm-tuấn-phong) | Giới hạn tải, cô lập tài nguyên, xử lý sự cố và giám sát | Khi có 20 luồng đăng nhập liên tục, thông lượng đọc tăng **72,89 → 199,84 RPS**. |

## Kết quả kiểm tải

Nhóm chạy lần lượt bản gốc `35503aa` và bản tích hợp `e0e7dfc` trên cùng máy Kaggle **4 vCPU**, mỗi bản có **50.021 sơ đồ**. Notebook kiểm tải của nhóm dùng Locust để mô phỏng sáu thao tác chung, với trọng số 14 lượt đọc cho mỗi lượt cập nhật.

**RPS** là số yêu cầu xử lý mỗi giây. **p95** là thời gian phản hồi ở phân vị 95. Ví dụ, p95 bằng 1.800 ms nghĩa là khoảng 95% yêu cầu hoàn thành trong 1,8 giây. Một mức tải đạt khi p95 ≤ 2.000 ms và tỷ lệ lỗi Locust ≤ 5%.

| Người dùng đồng thời | RPS trước → sau | Hệ số tăng RPS | p95 trước → sau (ms) | Giảm p95 | Bản đạt tiêu chí |
|---:|---:|---:|---:|---:|---|
| 10 | 203,44 → 341,37 | 1,68× | 93 → 60 | 35,5% | Cả hai |
| 50 | 236,80 → 465,83 | 1,97× | 470 → 230 | 51,1% | Cả hai |
| 100 | 253,95 → 564,80 | **2,22×** | 940 → 480 | 48,9% | Cả hai |
| 200 | 266,69 → 562,57 | 2,11× | 1.800 → 1.200 | 33,3% | Cả hai |
| **400** | **270,54 → 590,82** | **2,18×** | **2.600 → 1.800** | **30,8%** | **Chỉ bản cải tiến** |
| 600 | 274,14 → 588,82 | 2,15× | 3.200 → 2.100 | 34,4% | Cả hai đều vượt ngưỡng p95 |

**Thao tác nào cải thiện nhiều nhất?** Ở 200 người dùng, p95 khi mở sơ đồ 64 KiB giảm từ **1.100 xuống 96 ms** (91,3%) và p95 của yêu cầu cập nhật giảm từ **1.300 xuống 100 ms** (92,3%). Bốn thao tác danh sách đều có p95 là 1.300 ms, dù đã giảm 31,6–35,0%. Đây là nhóm thao tác cần ưu tiên đo tiếp khi tăng tải.

**Giới hạn quan sát được.** Bản gốc đạt đỉnh 274,14 RPS ở 600 người dùng. Bản cải tiến đạt đỉnh 590,82 RPS ở 400 người dùng. Khi tăng lên 600, thông lượng bản cải tiến gần như đi ngang và p95 vượt ngưỡng 100 ms. Các dịch vụ và bộ phát tải dùng chung một máy. Chưa có số đo giữa 400 và 600 người dùng để xác định chính xác ngưỡng quá tải.

> Locust ghi nhận **0,0% lỗi** ở cả hai bản trên sáu mức tải. Khi `PUT` gặp `409 Conflict`, kịch bản đọc lại phiên bản từ Primary và đánh dấu xung đột là đã xử lý. Vì vậy, số RPS gồm cả lượt đồng bộ lại và tỷ lệ lỗi này không cho biết bao nhiêu lần ghi đã thành công.

<details>
<summary><strong>Xem cấu hình, trọng số tác vụ và cách đo trên Kaggle</strong></summary>

- **Bản gốc (`35503aa`)** chạy 1 PostgreSQL Primary (`55431`, `shared_buffers=128MB`, `max_connections=80`) + 1 Spring Boot monolith (`8080`, heap `-Xms256m -Xmx512m`, HikariCP `max=10, minIdle=2`).
- **Bản tích hợp (`e0e7dfc`)** chạy PostgreSQL Primary (`55431`) + Read Replica (`55432`, Streaming Replication `pg_basebackup`, `hot_standby=on`), Redis Cache (`56379`, `256mb`, `allkeys-lru`) + Redis Queue (`56380`, `256mb`, `noeviction`, `appendonly=yes`), `backend-command` (`8081`, `-Xms256m -Xmx512m`), `backend-query` (`8082`, `-Xms256m -Xmx512m`, đọc Replica), `export-worker` (`8083`, `-Xms128m -Xmx256m`) và Nginx Gateway (`8088`, định tuyến `GET/HEAD` → Query, ghi → Command, bật `CACHE_MODE=redis`, `SERVER_COMPRESSION_ENABLED=true`).

| Thông số | Giá trị |
|---|---|
| Phần mềm | `OpenJDK 21.0.13.1`, `PostgreSQL 16.16`, `Redis`, `Nginx`, `Locust 2.48.0` (`FastHttpUser`, `--processes 2`, timeout `10s`) |
| Dữ liệu mỗi bản | 50.000 sơ đồ tạo bằng SQL, 1 sơ đồ đọc chi tiết 64 KiB và 20 sơ đồ dùng chung cho thao tác ghi. Trong 50.000 sơ đồ có 15.000 thuộc tài khoản đo và 5.000 công khai. Mỗi sơ đồ có khoảng 8 KiB dữ liệu, cứ 97 dòng có một tiêu đề chứa `needle`. |
| Thời lượng | Làm nóng 15 giây với 10 người dùng. Đo 25 giây ở mỗi mức 10 và 50 người dùng, 30 giây ở mỗi mức còn lại. |
| Phạm vi | Các tác vụ danh sách dùng `page` và `size`. Notebook nâng hạn mức yêu cầu để đo thông lượng, tắt MinIO và không phát tác vụ xuất tệp. |

| Tỷ trọng | Endpoint | Mục tiêu đánh giá |
|---:|---|---|
| `3` | `GET /api/v1/diagrams?page=0&size=20` | Danh sách cá nhân trang đầu |
| `3` | `GET /api/v1/diagrams?diagramType=UML&title=needle&page=0&size=20` | Lọc theo loại kết hợp tìm kiếm chuỗi con không phân biệt hoa thường |
| `2` | `GET /api/v1/diagrams?page=250&size=20` | Phân trang sâu ở `OFFSET 5.000` |
| `3` | `GET /api/v1/diagrams/public?page=0&size=20` | Danh sách sơ đồ công khai |
| `3` | `GET /api/v1/diagrams/{id}` | Đọc lặp sơ đồ 64 KiB, chấp nhận phản hồi nén |
| `1` | `PUT /api/v1/diagrams/{id}` | Cập nhật có kiểm tra phiên bản, đọc lại khi gặp xung đột |

</details>

<details>
<summary><strong>Xem RPS, p50 và p95 từng API ở 100 và 200 người dùng</strong></summary>

**100 người dùng** · p50 toàn hệ thống giảm từ 330 xuống 91 ms.

| Thao tác | RPS (trước → sau) | p50 ms (trước → sau) | p95 ms (trước → sau) | Mức giảm p95 | Lỗi Locust |
|---|---|---|---|---:|---:|
| `GET /diagrams (page=0)` | 49,44 → 107,62 (2,18×) | 390 → 170 | 1.000 → 550 | 45,0% | 0 / 0 |
| `GET /diagrams (filter+search)` | 47,36 → 108,58 (2,29×) | 410 → 190 | 1.000 → 560 | 44,0% | 0 / 0 |
| `GET /diagrams (deep page=250)` | 32,49 → 72,32 (2,23×) | 390 → 190 | 970 → 540 | 44,3% | 0 / 0 |
| `GET /diagrams/public` | 48,51 → 107,45 (2,21×) | 410 → 160 | 1.000 → 510 | 49,0% | 0 / 0 |
| `GET /diagrams/{id} (64 KiB)` | 48,97 → 108,67 (2,22×) | 200 → 42 | 580 → 110 | **81,0%** | 0 / 0 |
| `GET /diagrams/{id} (resync)` | 10,83 → 22,91 (2,12×) | 200 → 44 | 550 → 110 | 80,0% | 0 / 0 |
| `PUT /diagrams/{id}` | 16,35 → 37,25 (2,28×) | 220 → 61 | 710 → 130 | **81,7%** | 0 / 0 |

**200 người dùng** · p50 toàn hệ thống giảm từ 610 xuống 81 ms.

| Thao tác | RPS (trước → sau) | p50 ms (trước → sau) | p95 ms (trước → sau) | Mức giảm p95 | Lỗi Locust |
|---|---|---|---|---:|---:|
| `GET /diagrams (page=0)` | 47,94 → 110,65 (2,31×) | 720 → 430 | 1.900 → 1.300 | 31,6% | 0 / 0 |
| `GET /diagrams (filter+search)` | 49,13 → 107,39 (2,19×) | 770 → 440 | 1.900 → 1.300 | 31,6% | 0 / 0 |
| `GET /diagrams (deep page=250)` | 34,97 → 70,35 (2,01×) | 750 → 430 | 2.000 → 1.300 | 35,0% | 0 / 0 |
| `GET /diagrams/public` | 52,27 → 105,78 (2,02×) | 750 → 410 | 1.900 → 1.300 | 31,6% | 0 / 0 |
| `GET /diagrams/{id} (64 KiB)` | 52,04 → 106,44 (2,05×) | 310 → 35 | 1.100 → 96 | **91,3%** | 0 / 0 |
| `GET /diagrams/{id} (resync)` | 12,91 → 25,71 (1,99×) | 260 → 37 | 1.100 → 98 | 91,1% | 0 / 0 |
| `PUT /diagrams/{id}` | 17,43 → 36,25 (2,08×) | 450 → 48 | 1.300 → 100 | **92,3%** | 0 / 0 |

`resync` là lượt đọc phát sinh sau xung đột. Mọi đường dẫn trong hai bảng đều có tiền tố `/api/v1`.

</details>

## Các cải tiến và kết quả đo riêng

Kết quả kiểm tải ở trên phản ánh công sức chung của cả nhóm. Các mục dưới đây trình bày phần triển khai của từng thành viên và phép đo dùng để đánh giá phần việc đó.

### Lê Hồng Quân

**Truy vấn danh sách và kiến trúc dữ liệu.** Quân tối ưu cách lấy danh sách sơ đồ, tách các dịch vụ đọc và ghi cho sơ đồ và phiên bản, đồng thời cấu hình PostgreSQL Primary/Replica.

#### Giảm số câu SQL và lượng dữ liệu đọc

Trước đây, ứng dụng tải cả nội dung JSON để hiển thị danh sách. Quân chỉ lấy các trường cần hiển thị, gộp đếm tổng và lấy trang trong một câu SQL rồi bổ sung chỉ mục V6 theo chủ sở hữu, loại, thứ tự cập nhật, trạng thái công khai và tiêu đề.

| Trang đầu của chủ sở hữu, 20 sơ đồ | Số câu SQL | Byte dữ liệu cột qua JDBC | Trung vị JDBC |
|---|---:|---:|---:|
| Truy vấn cũ dựng lại, cùng thứ tự sắp xếp | 4 | 175.898 | 6,802 ms |
| Chỉ lấy metadata, gộp truy vấn | 1 | 2.700 | 3,345 ms |
| Giữ nguyên truy vấn, thêm chỉ mục V6 | 1 | 2.700 | **1,357 ms** |

Trên 15.000 sơ đồ, sau 10 lượt làm nóng và 5 lượt đo, trung vị giảm **80,05%**. Khi chỉ thay V6 trong phép đo HTTP với 10 người dùng, thông lượng trang đầu tăng từ 274,72 lên 346,53 RPS (**26,1%**).

- **Cuộn tuần tự.** Phong triển khai phân trang cursor ban đầu (`efb70d3`, `543e3be`). Quân tích hợp cơ chế này vào nhánh đọc CQRS (`857d378`). Khi đã có mốc `(updated_at, id)` của dòng thứ 2.000, cursor lấy tối đa 21 dòng, trả 20 dòng và dùng dòng dư để xác định `hasNext`. So với `OFFSET` kèm đếm tổng, trung vị JDBC giảm **2,640 → 0,757 ms** (nhanh gấp **3,49 lần**), số lượt truy cập khối trong bộ đệm giảm **130 → 3**. Nhóm giữ `OFFSET` cho trường hợp cần nhảy trang hoặc biết tổng số trang.
- **Duyệt danh sách công khai.** Quân tạo bảng `diagram_index` ở V8 để lưu metadata và dùng trigger đồng bộ trong cùng giao dịch ghi. Trên 5.000 sơ đồ, thời gian PostgreSQL ở trang công khai sâu dùng `OFFSET` giảm **0,339 → 0,236 ms**. V8 nhanh hơn ở 4/8 tình huống, ngang ở 1 và chậm hơn ở 3. Tìm tên bằng cursor tăng từ 0,121 lên 0,314 ms, còn bảng mới và chỉ mục tốn thêm 2,148 MiB.

#### Định tuyến đọc và ghi

Quân tách nhánh Query và Command trong ứng dụng. Trang cấu hình Nginx để chuyển yêu cầu tới đúng nhánh. Query có thể đọc từ Replica, còn Command ghi vào Primary. Khi cần xem ngay dữ liệu vừa sửa, client gửi `X-Read-Preference: primary`. Kiểm tra định tuyến cho thấy cả 20 lượt đọc thông thường đi tới Replica và cả 20 lượt có chỉ định Primary đi tới Primary.

Trong phép đo riêng kéo dài 5 giây với 10 người dùng và 5.000 sơ đồ, mỗi chu kỳ gồm 9 lần đọc và 1 lần ghi. Khi giữ hai tiến trình và chuyển đọc sang Replica, tổng thông lượng tăng **273,08 → 318,04 RPS** và p95 ghi giảm **97,39 → 85,98 ms**. Cấu hình một tiến trình vẫn đạt 332,57 RPS.

Trong lần kiểm tải chung, HikariCP ghi nhận **66.236 lượt dùng kết nối Replica và 384 lượt dùng Primary** trên riêng `backend-query`. Replica chiếm **99,42%** số lượt dùng kết nối ở nhánh này.

[Báo cáo Quân, tr. 2 · SQL và cursor](output/pdf/Le-Hong-Quan-DiagramIO-v2.pdf#page=2) · [Tr. 3–5 · V8 và CQRS](output/pdf/Le-Hong-Quan-DiagramIO-v2.pdf#page=3) · [Mã truy vấn](src/main/java/com/diagramio/infrastructure/diagram/DiagramQueryRepositoryAdapter.java) · [Định tuyến đọc](src/main/java/com/diagramio/infrastructure/datasource/ReadConsistencyFilter.java) · [↑ Thành viên](#đóng-góp-của-từng-thành-viên)

### Trần Đức Mạnh

**Chia sẻ, cache và tải tệp.** Mạnh bổ sung thời hạn và bộ lọc cho liên kết, triển khai cache trên một hoặc nhiều instance và xây dựng bộ dựng tệp cùng dịch vụ cấp URL tải từ MinIO.

#### Kiểm soát quyền chia sẻ và giảm truy vấn lặp

Liên kết mới mặc định hết hạn sau 7 ngày. Chủ sở hữu có thể lọc theo trạng thái, đổi quyền và thu hồi. Liên kết cũ chưa đặt hạn vẫn dùng được đến khi bị thu hồi. Trong kiểm thử, người dùng liên kết `view` nhận `403` khi sửa. Sau khi chủ sở hữu đổi quyền sang `edit`, cùng liên kết đó sửa được sơ đồ mà vẫn giữ hạn ban đầu.

| Cải tiến | Cách kiểm chứng | Kết quả |
|---|---|---|
| Caffeine lưu sơ đồ và thông tin liên kết trong từng tiến trình | 1.000 lượt đọc sau khi làm nóng, 5 cách truy cập cùng sơ đồ 64 KiB | Hibernate ghi nhận **1.600 → 0 câu SQL**. p95 giảm 21,0–58,9% tùy cách truy cập. |
| Redis chia sẻ cache giữa hai instance, Pub/Sub báo xóa dữ liệu cũ sau khi ghi thành công | 100 lượt đọc xen kẽ 3 lần ghi, so với tắt cache | **143 → 9 câu SQL** (giảm 93,71%). p95 đọc giảm **14,647 → 6,318 ms**. Thông lượng đọc tăng **93,48 → 317,60 lượt/giây**. |

Bộ đo ghi nhận đủ **3/3 thông báo** xóa cache giữa hai instance. Mỗi lượt đọc vẫn kiểm tra quyền, nhưng thông báo có thể đến muộn. Trong một lần thử riêng, tiến trình thứ hai đọc bản cũ một lần rồi thấy bản mới sau khoảng 124 ms.

#### Dựng tệp và cấp quyền tải trực tiếp

Mạnh triển khai bộ dựng **JSON, SVG và PNG**, lớp kết nối MinIO và API cấp URL ký sẵn (Valet Key). Worker do Trang triển khai gọi bộ dựng này. Mỗi lần thử ghi vào một đường dẫn riêng để worker cũ không ghi đè kết quả mới.

Trong 40 lượt tải tuần tự, lượng dữ liệu phản hồi qua Spring Boot giảm **99,963%**, từ 75.997.080 xuống 28.237 byte, vì client tải tệp trực tiếp từ MinIO. Client cần thêm một lượt HTTP để xin URL, khiến p95 trên localhost tăng **61,770 → 75,320 ms**. Phép đo so sánh JSON chi tiết qua API với JSON xuất có cấu trúc khác. URL đã cấp còn dùng được đến khi hết hạn, mặc định 60 giây.

Trong kiểm thử tích hợp trên `e0e7dfc`, Mạnh gọi thành công **25/25 thao tác OpenAPI** ít nhất một lần. Cả **81/81 phản hồi** trả đúng mã HTTP dự kiến, bao gồm các trường hợp từ chối truy cập. Mạnh cũng tải và kiểm tra 6 tệp thật từ MinIO qua hai cách cấp URL.

[Báo cáo Mạnh, tr. 2–3 · Chia sẻ và cache](output/pdf/bao-cao-chuan-tran-duc-manh%20%281%29.pdf#page=2) · [Tr. 4–5 · MinIO và kiểm thử](output/pdf/bao-cao-chuan-tran-duc-manh%20%281%29.pdf#page=4) · [Đồng bộ Redis](src/main/java/com/diagramio/infrastructure/cache/RedisCacheBackplane.java) · [Bộ dựng tệp](src/main/java/com/diagramio/infrastructure/export/DiagramExportRendererAdapter.java) · [↑ Thành viên](#đóng-góp-của-từng-thành-viên)

### Nguyễn Thùy Trang

**Lịch sử phiên bản, cổng API và xuất tệp bất đồng bộ.** Trang tối ưu truy vấn lịch sử, bổ sung kiểm tra khi khôi phục, cấu hình Gzip và Nginx, đồng thời triển khai API tiếp nhận yêu cầu xuất, hàng đợi và worker.

#### Xem lịch sử và khôi phục an toàn

Trước đây, hệ thống đọc toàn bộ nội dung từng bản chụp dù danh sách chỉ hiển thị thông tin mô tả. Trang loại bỏ phần dữ liệu thừa ngay tại truy vấn rồi bổ sung phân trang. Thử nghiệm gồm **100 người dùng và 500 phiên bản, mỗi phiên bản 212 KB**.

| Cách lấy lịch sử | Số mục trả về | p95 yêu cầu thành công | Tỷ lệ lỗi |
|---|---:|---:|---:|
| Đọc cả nội dung bản chụp từ cơ sở dữ liệu | 500 | 58.576,76 ms | 48,29% |
| Chỉ đọc thông tin mô tả | 500 | **846,06 ms** | **0%** |
| Phân trang ngay tại cơ sở dữ liệu | 10 mục đầu | **615,59 ms** | **0%** |

Hai dòng đầu trả cùng số mục. Dòng cuối đo thời gian mở trang đầu. Báo cáo dùng trung vị p95 qua các lượt chạy và chỉ còn số liệu tổng hợp của bản gốc.

**Khôi phục đồng thời.** Trang bổ sung trường bắt buộc `expectedVersion` để client gửi phiên bản sơ đồ đang xem. Máy chủ khóa dòng, kiểm tra phiên bản, sao lưu trạng thái hiện tại và khôi phục trong cùng giao dịch. Khi hai yêu cầu cùng gửi một phiên bản, kiểm thử ghi nhận **một `200`, một `409` và đúng một bản sao lưu**.

#### Giảm dữ liệu truyền và bảo vệ cổng API

- **Gzip** giảm **64–83,52%** dung lượng phản hồi JSON trên ba bộ dữ liệu. Trong phép đo trên cùng mã nguồn với cache tắt, bật nén làm CPU Java tăng và RPS giảm ở cả 9 cấu hình trên localhost.
- **Nginx** định tuyến yêu cầu đọc và ghi, chặn truy cập công khai vào `/actuator`, che token chia sẻ trong nhật ký truy cập và giới hạn lưu lượng xác thực. Trong bài thử với Nginx thật và backend mô phỏng, **93/96 yêu cầu** bị chặn trước khi tới backend.
- **Giới hạn đầu vào** áp dụng cho cả yêu cầu gửi theo từng khối. Tổng nội dung HTTP vượt 8 MiB nhận `413`. Riêng dữ liệu sơ đồ vượt 2 MiB vẫn nhận `400`.

#### Xuất tệp qua Redis Streams

Bản gốc chưa hỗ trợ xuất tệp. Trang triển khai cơ chế ghi tác vụ, bản chụp bất biến và bản ghi chờ gửi (outbox) trong một giao dịch PostgreSQL. Phản hồi `202` xác nhận đã lưu yêu cầu. Worker nhận việc qua Redis Streams, gọi bộ dựng tệp của Mạnh và chỉ được cập nhật kết quả khi còn quyền xử lý tác vụ.

Phép đo cục bộ so sánh **hai bản đã có chức năng xuất tệp**, với 100 yêu cầu xuất cùng một phiên bản JSON khoảng 1,9 MB. Trang cho các tác vụ dùng chung một bản chụp, giảm dữ liệu đọc khi kiểm tra quyền và tái sử dụng bộ phân tích JWT.

| Chỉ số | Trước tối ưu | Sau tối ưu |
|---|---:|---:|
| p95 tiếp nhận yêu cầu xuất | 10.841,37 ms | **2.071,01 ms** |
| Thời gian hoàn tất cả 100 tác vụ | 19,33 giây | **8,92 giây** |
| Dung lượng lưu bản chụp | 188,41 MiB | **1,95 MiB** |
| Số tác vụ hoàn tất | 100/100 | 100/100 |
| p95 đọc danh sách trong cùng 20 giây | 99,09 ms | 106,28 ms |

Lợi ích lưu trữ đến từ việc dùng **1 bản chụp thay cho 100** khi các tác vụ cùng phiên bản. Trong thử nghiệm ngắt Redis Queue, API vẫn nhận yêu cầu và worker hoàn tất sau khi hàng đợi hoạt động trở lại.

[Báo cáo Trang, tr. 2–4 · Lịch sử và Gzip](output/pdf/00_Bao_cao_tong_hop_Trang.pdf#page=2) · [Tr. 5–6 · Nginx và hàng đợi](output/pdf/00_Bao_cao_tong_hop_Trang.pdf#page=5) · [Tr. 7–9 · Xuất tệp](output/pdf/00_Bao_cao_tong_hop_Trang.pdf#page=7) · [Cấu hình Nginx](deploy/multi-instance/nginx.conf) · [Worker](src/main/java/com/diagramio/infrastructure/export/AsyncExportRuntime.java) · [↑ Thành viên](#đóng-góp-của-từng-thành-viên)

### Phạm Tuấn Phong

**Điều tiết tải, chịu lỗi và giám sát.** Phong đặt hạn mức trong ứng dụng, cô lập các tác vụ tốn tài nguyên và cấu hình cách xử lý khi Replica, Redis hoặc MinIO gặp sự cố. Thử nghiệm trên Kaggle so sánh `8f37c9c` với `6bc8bac` trên 2.000 sơ đồ.

#### Giới hạn tải và bảo vệ luồng đọc

Phong đặt hạn mức theo nhóm yêu cầu tại `RateLimitFilter`. Với cấu hình mặc định, ứng dụng trả `429` cho **25/85** lượt đọc ẩn danh, **30/230** lượt đọc đã đăng nhập và **15/45** lượt cập nhật dung lượng lớn. Các kết quả tương ứng với hạn mức 60, 200 và 30 yêu cầu/phút.

Bulkhead giới hạn riêng số tác vụ BCrypt và ghi sơ đồ chạy song song. Circuit Breaker tạm ngừng gọi dịch vụ liên tục gặp lỗi. Phong chỉ cho phép thử lại với các thao tác đọc và thao tác MinIO có thể lặp an toàn. Kiểm thử ghi sai phiên bản trả `409` và ghi nhận **0 lần thử lại**.

| Tình huống | Cách xử lý | Kết quả trước → sau |
|---|---|---|
| 20 luồng đăng nhập liên tục cùng 4 luồng đọc | Giới hạn 4 tác vụ BCrypt đồng thời, trả `503` khi hết chỗ | Đọc tăng **72,89 → 199,84 RPS** (2,74×), p95 giảm **78 → 30 ms**. Hệ thống từ chối 2.121 lượt đăng nhập quá tải. |
| Dừng Read Replica | Chuyển truy vấn về Primary | **2/22 → 499/499** yêu cầu trả `200`. p95 giảm **3.021,19 → 9,62 ms**. |
| Redis Cache ngừng phản hồi | Bỏ qua cache và đọc PostgreSQL | Cả hai bản đều trả `200` cho 20/20 lượt. Trung vị giảm **2.016,38 → 14,22 ms**. |
| MinIO ngừng phản hồi | Trả `503` kèm `Retry-After` khi mạch mở | Cả hai bản đều từ chối 10/10 lượt. Trung vị giảm **2.019,16 → 17,79 ms**, nhưng lượt đầu thử lại mất 6,33 giây và p95 tăng lên 3.491,76 ms. |

#### Giám sát và kiểm tra phục hồi

Phong tách kiểm tra tiến trình và trạng thái sẵn sàng, lưu kết quả `/api/v1/health` trong 2 giây và theo dõi các dịch vụ qua Prometheus/Grafana. Với 10 luồng truy vấn trong 5 giây, thông lượng kiểm tra sức khỏe tăng **391,2 → 437,0 RPS**. Khi kiểm tra cụm triển khai, Docker báo **11/11 container** hoạt động bình thường và Prometheus thu thập được số liệu từ **3/3 nguồn**.

Khi Phong thử ngắt MinIO trong cụm tích hợp, hệ thống mở mạch bảo vệ và tác vụ xuất hoàn tất sau khi MinIO hoạt động trở lại. Trong bài thử riêng với 20 tác vụ xuất JSON, cả **20/20** yêu cầu nhận `202` và hoàn tất sau **21,62 giây**. Kịch bản này dùng dữ liệu và cấu hình khác với phép đo 100 tác vụ của Trang.

[Báo cáo Phong, tr. 2–3 · Giới hạn tải](output/pdf/Bao-cao-Tong-hop-TuanPhong-Kaggle.pdf#page=2) · [Tr. 4–5 · Thử sự cố và giám sát](output/pdf/Bao-cao-Tong-hop-TuanPhong-Kaggle.pdf#page=4) · [Bộ giới hạn](src/main/java/com/diagramio/api/security/RateLimitFilter.java) · [Kiểm thử chịu lỗi](src/test/java/com/diagramio/infrastructure/resilience/ResilienceCircuitBreakerAndRetryTest.java) · [↑ Thành viên](#đóng-góp-của-từng-thành-viên)

## Nguồn đối chiếu

Chọn tên thành viên để mở báo cáo PDF tương ứng. Cột bên phải ghi số trang của từng nội dung.

| Thành viên | Nội dung và vị trí trong báo cáo |
|---|---|
| [Lê Hồng Quân](output/pdf/Le-Hong-Quan-DiagramIO-v2.pdf) | Tr. 1–2 · Truy vấn danh sách, V6 và cursor. Tr. 3–5 · `diagram_index`, CQRS, Primary/Replica và chi phí lưu trữ. |
| [Trần Đức Mạnh](output/pdf/bao-cao-chuan-tran-duc-manh%20%281%29.pdf) | Tr. 2–3 · Chia sẻ, Caffeine và Redis. Tr. 4–5 · Dựng tệp, MinIO, Valet Key và kiểm thử tích hợp. |
| [Nguyễn Thùy Trang](output/pdf/00_Bao_cao_tong_hop_Trang.pdf) | Tr. 2–4 · Lịch sử, Gzip và khôi phục. Tr. 5–9 · Gateway, Redis Streams, worker và đối chứng 100 tác vụ xuất. |
| [Phạm Tuấn Phong](output/pdf/Bao-cao-Tong-hop-TuanPhong-Kaggle.pdf) | Tr. 2–4 · Điều tiết tải, cô lập tài nguyên và thử sự cố. Tr. 5 · Kiểm tra cụm triển khai và giám sát. |

**Chạy lại kiểm tải.** Mở `Kiểm tải.ipynb` trên Kaggle, bật Internet và chọn Accelerator **None**. Đặt `BASELINE_REF = "35503aa"` và `CURRENT_REF = "e0e7dfc"` để cố định hai bản đã đo vì notebook mặc định lấy `main`. Chọn **Run All**. Mục 6 hiển thị bảng và biểu đồ, mục 7 đóng gói kết quả để tải về.

## Chạy thử

Dự án dùng Java 21, Spring Boot, PostgreSQL và Flyway. Cấu hình [Docker Compose ở thư mục gốc](docker-compose.yml) chạy một instance. Xem [OpenAPI](docs/openapi.yaml) để tra cứu hợp đồng API.

Để chạy cụm pha 2, tạo `deploy/multi-instance/.env` từ [cấu hình mẫu](deploy/multi-instance/.env.example), thay các giá trị bí mật và đặt `REDIS_QUEUE_PASSWORD_FILE` trỏ tới tệp riêng bên ngoài kho mã chứa đúng 64 ký tự hex ngẫu nhiên. Từ thư mục gốc, chạy các lệnh sau.

```sh
docker compose --env-file deploy/multi-instance/.env -f deploy/multi-instance/compose.yml build backend-command
docker compose --env-file deploy/multi-instance/.env -f deploy/multi-instance/compose.yml up -d --wait
curl http://127.0.0.1:8088/api/v1/health
```

[Cấu hình cụm](deploy/multi-instance/compose.yml) · [Luồng nghiệp vụ](docs/luong-nghiep-vu.md) · [Xuất tệp bất đồng bộ](docs/async-export.md) · [Giám sát](docs/huong-dan-giam-sat-metrics.md)
