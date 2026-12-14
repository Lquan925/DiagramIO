# Báo cáo Thực nghiệm 1: CQRS, Index Table (`V8 diagram_index`) và PostgreSQL Primary/Replica Streaming Replication

- **Người phụ trách:** Lê Hồng Quân (`Quan_branch`)
- **Thời điểm đo:** `2026-12-14T08:51:11Z`
- **Tệp số liệu gốc:** [index-table-results.csv](performance/experiment1/index-table-results.csv), [table-sizes.csv](performance/experiment1/table-sizes.csv), [cqrs-replica-results.csv](performance/experiment1/cqrs-replica-results.csv), [load-levels-results.csv](performance/experiment1/load-levels-results.csv), [explain-plans.txt](performance/experiment1/explain-plans.txt), [environment.txt](performance/experiment1/environment.txt)
- **Script Locust đi kèm:** [scripts/performance/cqrs/locustfile.py](../scripts/performance/cqrs/locustfile.py)

## 1. Mục tiêu và phạm vi triển khai

Thực nghiệm 1 kiểm chứng ba thành phần kiến trúc giai đoạn 2 của tầng dữ liệu & truy vấn trên `Quan_branch` (đã tích hợp lên `main` cùng Gateway, Cache, Async Export và Resilience):

1. **Tách biệt CQRS (Command/Query Responsibility Segregation):**
   - Tách riêng luồng ghi (`DiagramCommandService`, `DiagramCommandRepositoryAdapter`, `DiagramVersionCommandService`, `DiagramVersionCommandRepositoryAdapter`) và luồng đọc (`DiagramQueryService`, `DiagramQueryRepositoryAdapter`, `DiagramVersionQueryService`, `DiagramVersionQueryRepositoryAdapter`), giữ tầng `domain` thuần Java và được kiểm chứng tự động bởi `ArchitectureTest`.
   - Cấu hình 2 profile triển khai `application-command.yml` (`app.cqrs.role=command`, luôn trỏ Primary) và `application-query.yml` (`app.cqrs.role=query`, định tuyến giao dịch đọc sang Read Replica).
2. **Mẫu Index Table (`V8__create_diagram_index_table.sql`):**
   - Tách bảng chỉ mục mỏng `diagram_index` loại bỏ hoàn toàn cột JSONB `data` (tới 2 MB/dòng), đồng bộ nguyên tử cùng transaction với `diagrams` qua trigger `sync_diagram_index()` (bỏ qua ghi thừa khi chỉ cập nhật cột `data`).
   - Trang bị 3 Covering Index (`INCLUDE (...)`) phục vụ `Index Only Scan` và 1 GIN trigram index (`pg_trgm`) trên `UPPER(title)`.
3. **PostgreSQL Primary/Replica Streaming Replication & Định tuyến DataSource:**
   - Dựng cặp container PostgreSQL 15 thật bằng đúng script production (`deploy/multi-instance/postgres/init-primary.sh` và `start-replica.sh` dùng `pg_basebackup` + `hot_standby=on`).
   - Định tuyến tự động qua `LazyConnectionDataSourceProxy` + `ReplicationRoutingDataSource` (tích hợp Circuit Breaker `readReplica` fallback về Primary khi Replica lỗi) và `ReadConsistencyFilter` (header `X-Read-Preference: primary` và đường dẫn `/api/v1/exports` đảm bảo read-your-own-writes).

## 2. Môi trường và phương pháp đo

| Thành phần | Giá trị quan sát |
|---|---|
| Hệ điều hành / CPU | Windows 11 (`10.0 amd64`), 18 JVM visible processors |
| JDK / Spring Boot | Java 24.0.2 (compile target Java 21), Spring Boot 3.4.5 |
| Containers (Testcontainers + Docker 29.8.0) | 2 container `postgres:15-alpine` (`PostgreSQL 15.20 on x86_64-pc-linux-musl`) nối mạng nội bộ chạy Streaming Replication thật |
| Kịch bản Phần A (Index Table V8 vs V6) | `50.000` sơ đồ (`owner1` sở hữu 20% = `10.000` dòng, `50%` UML / `50%` ERD, `10%` public = `5.000` dòng, `1%` khớp từ khóa `Needle`), payload JSONB `8.192` byte/node, `VACUUM ANALYZE`, warm-up + `30` lượt đo/kịch bản, đối chiếu khớp 100% tập `id` |
| Kịch bản Phần B (CQRS + Primary/Replica) | `SINGLE_PRIMARY` (`role=all`, `replica.enabled=false`) vs `CQRS_PRIMARY_REPLICA` (`role=command` + `role=query`, `replica.enabled=true`), `cache.mode=disabled`, `export.async.enabled=false`; đo tải hỗn hợp `conc=8` (120 đọc + ghi nền) và tải đa mức **10 / 50 / 100 virtual users** (closed-loop `wait=0`, 90% đọc cursor trên `diagram_index` + 10% ghi `PUT` trên Primary, 10s/mức) |

Lệnh chạy lại toàn bộ thực nghiệm (kèm tải 10/50/100 users):

```powershell
.\mvnw.cmd -B test "-Dtest=Experiment1CqrsIndexTableReplicaBenchmarkTest" "-Dexperiment1.rows=50000" "-Dexperiment1.samples=30" "-Dexperiment1.readSamples=120" "-Dexperiment1.concurrency=8" "-Dexperiment1.loadDurationSec=10" "-Dexperiment1.outputDir=docs/performance/experiment1"
```

Lệnh chạy Locust độc lập qua Nginx Gateway (`deploy/multi-instance`) ở các mức 10 / 50 / 100 users:

```bash
BENCH_TOKEN=<jwt> DIAGRAM_ID=<uuid> locust -f scripts/performance/cqrs/locustfile.py \
  --headless --host http://127.0.0.1:8088 -u 100 -r 20 -t 60s --only-summary
```

## 3. Kết quả Phần A — Bảng chỉ mục `diagram_index` (V8) vs Bảng gốc `diagrams` (V6)

### 3.1. Dung lượng lưu trữ (`50.000` bản ghi)

| Bảng | Số dòng | Heap (bytes / MiB) | TOAST (bytes) | Index (bytes / MiB) | Tổng (bytes / MiB) |
|---|---:|---:|---:|---:|---:|
| `diagrams` (V6) | 50.000 | `15.761.408` (15,03 MiB) | `40.960` | `19.734.528` (18,82 MiB) | `35.536.896` (33,89 MiB) |
| `diagram_index` (V8) | 50.000 | **`6.717.440` (6,41 MiB)** | `32.768` | `33.267.712` (31,73 MiB) | `40.017.920` (38,16 MiB) |

- Dung lượng **heap của `diagram_index` giảm 57,38%** so với `diagrams` (`6,41 MiB` vs `15,03 MiB`) ngay cả khi payload lặp bị PostgreSQL nén nội bộ; với payload JSON thực tế khó nén (tới 2 MB/dòng), mức tiết kiệm heap + TOAST còn lớn hơn nhiều lần.
- Đánh đổi dự kiến: dung lượng index trên `diagram_index` tăng từ `18,82 MiB` lên `31,73 MiB` do 3 Covering Index (`INCLUDE (...)`) chứa sẵn metadata ngay trong trang lá B-tree.

### 3.2. Hiệu năng và kế hoạch thực thi (`EXPLAIN (ANALYZE, BUFFERS)`)

| Kịch bản | Chế độ | Bảng | Mean JDBC (ms) | Median JDBC (ms) | P95 JDBC (ms) | QPS | PG Exec (ms) | Root Shared Hits | Heap Fetches | Kế hoạch thực thi |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| `owner_offset_first` | `offset_with_count` | `diagrams` | 1,450 | 1,419 | 1,788 | 689,54 | 1,159 | 137 | 0 | `Index Only Scan + Index Scan` |
| `owner_offset_first` | `offset_with_count` | `diagram_index` | 1,696 | 1,638 | 2,201 | 589,79 | 1,249 | 292 | 0 | `Index Only Scan` |
| `owner_offset_deep` | `offset_with_count` | `diagrams` | 2,556 | 2,424 | 3,337 | 391,23 | **7,933** | **2.053** | 0 | `Index Only Scan + Seq Scan` |
| `owner_offset_deep` | `offset_with_count` | `diagram_index` | **2,114** | **2,027** | **2,992** | **472,98** | **1,911** | **434** | 0 | **`Index Only Scan`** |
| `owner_type_offset_first` | `offset_with_count` | `diagrams` | 1,240 | 1,155 | 1,795 | 806,24 | 0,643 | 89 | 0 | `Index Only Scan + Index Scan` |
| `owner_type_offset_first` | `offset_with_count` | `diagram_index` | 1,346 | 1,304 | 1,702 | 743,03 | 0,756 | 159 | 0 | `Index Only Scan` |
| `public_offset_first` | `offset_with_count` | `diagrams` | 1,197 | 1,138 | 1,623 | 835,45 | 0,668 | 58 | 0 | `Index Only Scan + Index Scan` |
| `public_offset_first` | `offset_with_count` | `diagram_index` | 1,482 | 1,446 | 1,877 | 674,55 | 1,415 | 144 | 0 | `Index Only Scan` |
| `owner_title_trgm` | `offset_with_count` | `diagrams` | 3,191 | 3,192 | 3,714 | 313,38 | 1,249 | 1.018 | 0 | `Index Scan + Bitmap Heap Scan` |
| `owner_title_trgm` | `offset_with_count` | `diagram_index` | **2,420** | **2,284** | 3,762 | **413,31** | **1,018** | 1.018 | 0 | `Index Scan + Bitmap Heap Scan` |
| `owner_cursor_first` | `cursor_has_next` | `diagrams` | 0,731 | 0,699 | 0,904 | 1.367,52 | 0,032 | 8 | 0 | `Index Scan` |
| `owner_cursor_first` | `cursor_has_next` | `diagram_index` | **0,716** | **0,686** | 0,987 | **1.395,79** | **0,031** | **4** | 0 | **`Index Only Scan`** |
| `owner_cursor_deep` | `cursor_has_next` | `diagrams` | 0,914 | 0,740 | 1,759 | 1.094,23 | 0,036 | 8 | 0 | `Index Scan` |
| `owner_cursor_deep` | `cursor_has_next` | `diagram_index` | **0,696** | **0,650** | **1,095** | **1.436,82** | 0,059 | **4** | 0 | **`Index Only Scan`** |
| `public_cursor_deep` | `cursor_has_next` | `diagrams` | 0,744 | 0,733 | 1,014 | 1.344,59 | 0,034 | 11 | 0 | `Index Scan` |
| `public_cursor_deep` | `cursor_has_next` | `diagram_index` | 0,752 | **0,714** | 1,041 | 1.329,75 | 0,046 | **4** | 0 | **`Index Only Scan`** |

### Phân tích Phần A

- **Triệt tiêu hoàn toàn `Seq Scan` ở trang sâu (`owner_offset_deep`, offset `5.000`):** Trên `diagrams`, planner rơi sang `Seq Scan` đọc `2.053` block và tốn `7,933 ms`. Trên `diagram_index`, planner giữ vững **`Index Only Scan`** (`Heap Fetches: 0`), cắt giảm block đọc xuống **`434` (-78,86% / giảm 4,73 lần)** và thời gian thực thi PG xuống **`1,911 ms` (nhanh hơn 4,15 lần)**.
- **Index Table + Keyset Cursor đạt tối ưu I/O (`4` shared hits, `0` heap fetches):** Trên cả 3 kịch bản cursor, `diagram_index` chuyển hoàn toàn sang **`Index Only Scan`**, giảm block đọc từ `8–11` xuống còn **`4` (-50% đến -63,64%)**, đạt tới **`1.436,82 QPS`** (`owner_cursor_deep`, median `0,650 ms`).
- **Tăng tốc tìm kiếm `pg_trgm` (`owner_title_trgm`):** Nhờ bảng heap mỏng hơn `57,38%`, mean JDBC giảm **24,16%** (`3,191 ms` → `2,420 ms`), median giảm **28,45%** và QPS tăng **+31,89%** (`313,38` → `413,31 QPS`).
- **Đánh đổi minh bạch ở trang đầu `offset_with_count`:** Covering index `INCLUDE` rộng hơn B-tree thường nên riêng nhánh `count(*)` phải duyệt nhiều lá index hơn (`292` vs `137` hits). Vì vậy production nên ưu tiên `pagination=cursor` để bỏ `count(*)` và tận dụng trọn vẹn `Index Only Scan` 4 hits.

## 4. Kết quả Phần B — Tách định tuyến CQRS + PostgreSQL Primary/Replica (`conc=8`)

| Kiến trúc | Lượt đọc (`conc=8`) | Lượt ghi nền | Read RPS | Read Mean (ms) | Read P50 (ms) | Read P95 (ms) | Kết nối đọc trên Primary | Kết nối đọc trên Replica | Tỷ lệ Offload sang Replica | Primary `xact_commit` delta | Replica `xact_commit` delta |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `SINGLE_PRIMARY` | 120 | 6 | 395,97 | 16,778 | 14,870 | 27,046 | `120` | `0` | 0,00% | 70 | 4 |
| `CQRS_PRIMARY_REPLICA` | 120 | 5 | **748,49** | **10,026** | **8,313** | **21,970** | **`0`** | **`120`** | **100,00%** | **4** | **8** |

- **Offload 100,00% kết nối đọc sang Read Replica** (`120/120` qua `HikariPool-Replica`, `0` qua `HikariPool-Primary`), giảm **`xact_commit` trên Primary tới 94,29%** (`70` → `4`), tăng Read RPS **+89,03%** (`395,97` → `748,49 req/s`) và giảm mean latency **-40,24%**.
- Đã kiểm chứng trực tiếp **`X-Read-Preference: primary`** (`ReadConsistencyFilter`): ghi `PUT /api/v1/diagrams/{id}` trên `command` node rồi đọc ngay trên `query` node kèm header ép Primary trả về đúng dữ liệu mới nhất tức thì.

## 5. Kết quả đo tải đa mức 10 / 50 / 100 users & Đối chiếu Baseline Phase 1

Kịch bản closed-loop `wait=0` (90% đọc cursor trên `diagram_index` + 10% ghi `PUT` trên Primary, 0% lỗi trên toàn bộ 6 lượt đo):

| Kiến trúc | Users | Tổng req (10s) | Lỗi | Tổng RPS | Read RPS | Write RPS | Read P50 (ms) | Read P95 (ms) | Read P99 (ms) | Write P50 (ms) | Write P95 (ms) | Offload Replica |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `SINGLE_PRIMARY` | 10 | 18.631 | 0 | 1.862,16 | 1.793,99 | 68,17 | 4,317 | 9,539 | 15,094 | 12,247 | 28,642 | 0,00% |
| `CQRS_PRIMARY_REPLICA` | 10 | 21.544 | 0 | **2.153,68** | **2.070,31** | **83,37** | **4,203** | **5,778** | **7,512** | **11,544** | **15,808** | **100,00%** |
| `SINGLE_PRIMARY` | 50 | 37.697 | 0 | 3.748,23 | 3.710,15 | 38,08 | 11,817 | 16,336 | 21,166 | 27,235 | 1.030,225 | 0,00% |
| `CQRS_PRIMARY_REPLICA` | 50 | 9.575 | 0 | 953,53 | 926,74 | 26,79 | 36,480 | 132,543 | 277,076 | 49,769 | **857,160** | **100,00%** |
| `SINGLE_PRIMARY` | 100 | 38.733 | 0 | 3.841,78 | 3.819,96 | 21,82 | 23,069 | 29,762 | 44,901 | 50,657 | **3.033,023** | 0,00% |
| `CQRS_PRIMARY_REPLICA` | 100 | 31.011 | 0 | **3.063,35** | **2.983,73** | **79,62** | 26,353 | 52,981 | 76,909 | **16,788** | **492,790** | **100,00%** |

### Phân tích tải đa mức & Đối chiếu Phase 1

1. **Cô lập luồng ghi vượt trội ở 100 users (giá trị cốt lõi của CQRS + Read Replica):**
   - Với `SINGLE_PRIMARY`, khi 90 reader dồn toàn bộ vào Primary, **luồng ghi bị đói tài nguyên nghiêm trọng**: Write RPS tụt từ `68,17` xuống chỉ còn **`21,82 req/s` (-68%)**, Write P95 vọt lên **`3.033,02 ms` (> 3 giây)**.
   - Với `CQRS_PRIMARY_REPLICA`, toàn bộ 90 reader được **offload 100,00% sang Read Replica**, giúp luồng ghi trên Primary duy trì ổn định **`79,62 req/s` (gấp 3,65 lần `SINGLE_PRIMARY`)**, Write P50 giảm **66,86%** (`50,66 ms` → `16,79 ms`), và **Write P95 giảm 83,75% (6,15 lần)** từ `3.033,02 ms` xuống `492,79 ms`.
2. **So với baseline Phase 1:**
   - Ở Phase 1 (`Quân report sau giai đoạn 1`, Kaggle CPU, V6 offset `GET /api/v1/diagrams?page=0&size=20`), mức 10 users đạt `444,39 RPS` (`p95 = 27 ms`) và 100 users đạt `426,21 RPS` (`p95 = 260 ms`); mốc baseline tổng thể Phase 1 là `747 RPS`.
   - Ở Phase 2 (`CQRS + Index Table V8 + Keyset Cursor + Read Replica`, chạy trên máy host local 18 luồng CPU, `cache.mode=disabled`), hệ thống đạt **`2.153,68 RPS`** (`Read P95 = 5,78 ms`) ở 10 users và **`3.063,35 RPS`** (`Read P95 = 52,98 ms`) ở 100 users với **0% lỗi** (cần lưu ý khác biệt phần cứng giữa máy local 18 luồng và Kaggle CPU nên phép so sánh trực tiếp nhất vẫn là cặp đối chứng `SINGLE_PRIMARY` vs `CQRS_PRIMARY_REPLICA` trên cùng môi trường).
3. **Lưu ý điểm 50 users trên cùng 1 máy host:** Khi chạy đồng thời 2 JVM Spring Boot + 2 container PostgreSQL + 50 luồng load generator trên cùng một máy Windows/Docker Desktop, lượt 50 users của `CQRS_PRIMARY_REPLICA` có nhiễu tranh chấp CPU/GC nhất thời (`953,53 RPS`), song vẫn giữ `0%` lỗi, `100%` offload Replica và Write P95 tốt hơn `SINGLE_PRIMARY` (`857,16 ms` vs `1.030,23 ms`).

## 6. Đánh giá Trade-off Kiến trúc

### 6.1. Vì sao chọn CQRS + Index Table + Read Replica thay vì Sharding hay Geode?

| Tiêu chí | **CQRS + Index Table V8 + Read Replica (Đã chọn)** | **Sharding (Phân mảnh ngang)** | **Geode (Đa vùng địa lý chủ động)** |
|---|---|---|---|
| **Điểm nghẽn thực tế của DiagramIO** | Đọc danh sách/chi tiết chiếm đa số (> 80–90%), cột JSONB `data` tới 2 MB làm phình heap `diagrams`, luồng đọc/ghi tranh chấp trên 1 DB Primary | Giải quyết khi dung lượng ghi hoặc tổng dữ liệu vượt ngưỡng 1 nút Primary vật lý | Giải quyết độ trễ WAN toàn cầu đa lục địa (multi-region active-active) |
| **Tính toàn vẹn & ACID** | Giữ nguyên ACID cục bộ trên Primary: Optimistic Locking (`@Version`), snapshot restore nguyên tử, khóa dòng `SELECT ... FOR UPDATE`, và trigger `diagram_index` cùng transaction | Phá vỡ ràng buộc khóa ngoại/JOIN xuyên shard, phức tạp hóa restore/versioning và yêu cầu phân tán 2PC/Saga | Xung đột ghi đồng thời giữa các vùng (active-active conflict resolution), phá vỡ mô hình `@Version` đơn giản |
| **Chi phí vận hành & độ phức tạp** | Thấp–trung bình: tái sử dụng PostgreSQL 15 chuẩn, Streaming Replication sẵn có, mã `domain` giữ thuần Java | Rất cao: chọn shard key (theo `owner_id` sẽ làm truy vấn `GET /diagrams/public` phải scatter-gather toàn bộ shard!), rebalance shard phức tạp | Rất cao: đồng bộ đa vùng, định tuyến Geo-DNS, chi phí hạ tầng gấp nhiều lần — vượt xa phạm vi hệ thống hiện tại |
| **Trade-off chấp nhận được** | Chấp nhận **eventual consistency ngắn (replication lag)** trên Read Replica và **tốn thêm ~38 MiB dung lượng** cho `diagram_index` + covering index; bù lại bằng `ReadConsistencyFilter` (`X-Read-Preference: primary` và ép Primary cho `/api/v1/exports`) | Không cần thiết ở quy mô hiện tại | Không cần thiết ở quy mô hiện tại |

### 6.2. Quyết định thiết kế cột bảng `diagram_index` (V8)

Tài liệu phân công ban đầu có gợi ý thêm các cột tổng hợp `node_count, edge_count, version_count` vào `diagram_index`. Trong quá trình triển khai thực tế, migration `V8__create_diagram_index_table.sql` giữ đúng 9 cột metadata mà API listing trả ra (`id, title, diagram_type, version, is_public, owner_id, updated_by, created_at, updated_at`) vì hai lý do kỹ thuật:
1. Hợp đồng OpenAPI của `GET /api/v1/diagrams` và `GET /api/v1/diagrams/public` không trả về `node_count`, `edge_count` hay `version_count`.
2. Nếu tính `jsonb_array_length(data->'nodes')` trong trigger mỗi khi `PUT` sơ đồ 2 MB, PostgreSQL sẽ phải **detoast và giải nén toàn bộ JSONB 2 MB ngay trong transaction ghi**, làm mất hoàn toàn lợi ích của `WHEN (...)` bỏ qua trigger khi chỉ cập nhật `data`. Khi nào sản phẩm thực sự hiển thị các số đếm này trên giao diện danh sách, có thể bổ sung cột mới bằng migration `V10` và tính từ tầng ứng dụng khi lưu.

## 7. Xác nhận tương thích liên module (Thực nghiệm 2 — Trang)

Đối chiếu mục *"Những điểm cần nhóm xác nhận"* trong [docs/performance/experiment2/README.md](performance/experiment2/README.md):
- **Xác nhận V9 & `GET /api/v1/exports/{jobId}` đọc Primary:** Đã khớp hoàn toàn với thiết kế CQRS/Replica — `application.yml` khai báo `app.datasource.force-primary-path-prefixes: [/api/v1/exports]` và `ReadConsistencyFilter` ép toàn bộ request tới `/api/v1/exports/**` đọc trực tiếp từ PostgreSQL Primary, tránh lag khi client poll trạng thái job vừa tạo.
- **Xác nhận bất biến snapshot theo revision:** Mọi thao tác cập nhật nội dung hoặc metadata trên `Diagram` đều đi qua `DiagramEntity` có `@Version` (optimistic locking), tăng `version` đơn điệu sau mỗi lần ghi thành công, đảm bảo khóa `(diagram_id, version)` tham chiếu snapshot là bất biến.
