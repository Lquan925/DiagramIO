# Báo cáo hiệu năng phân trang Keyset Cursor và chi phí count(*)

Báo cáo so sánh trực tiếp 4 phương án truy vấn danh sách trên schema V1 đến V6 của DiagramIO: Offset kèm `count(*)`, Offset không `count(*)`, Keyset Cursor kèm `hasNext`, và `count(*)` đơn lẻ qua 4 nhóm kịch bản gồm trang đầu, trang sâu, lọc theo `diagram_type` và tìm kiếm tên với `pg_trgm`. Dữ liệu đo gốc được lưu riêng tại [`docs/performance/cursor/`](performance/cursor/), giữ nguyên kết quả baseline giai đoạn 1 tại [`docs/performance/`](performance/).

## 1. Môi trường và cấu hình đo

Nguồn môi trường từ [`docs/performance/cursor/environment.txt`](performance/cursor/environment.txt):

- Thời điểm đo UTC: `2026-12-04T18:55:30.962007Z`
- Hệ điều hành và JVM: `Mac OS X 27.2.1 aarch64`, `Java 17.0.16`, 8 JVM visible processors
- PostgreSQL: `PostgreSQL 15.20 on aarch64-unknown-linux-musl` qua image `postgres:15-alpine`, `shared_buffers = 128MB`, `work_mem = 4MB`, `effective_cache_size = 4GB`, `max_parallel_workers_per_gather = 2`, `jit = on`
- Tập dữ liệu: `100.000` bản ghi `diagrams` với tổng dung lượng bảng và index V6 là `911.269.888` bytes, payload 8.192 ký tự ASCII mỗi node, 5 bản ghi trùng mỗi giây
- Phân bố: `owner1` sở hữu `20.000` bản ghi gồm 50% `UML` và 50% `ERD`, `is_public = true` có `10.000` bản ghi, từ khóa `Needle` khớp `990` bản ghi toàn bảng, `198` bản ghi của `owner1` và `99` bản ghi `owner1` loại `UML`
- Quy trình đo: `10` lần warm-up và `30` lượt đo tuần tự qua JDBC `PreparedStatement` ở trạng thái warm buffer cache, kích thước trang `20`, đối chiếu khớp 100% tập `id` và cờ `hasNext` giữa các phase

Lệnh chạy lại benchmark:

```bash
./scripts/performance/Run-CursorPaginationBenchmark.sh 100000 30 docs/performance/cursor
```

4 phase được đo:

- `offset_with_count`: CTE `WITH filtered AS NOT MATERIALIZED ...` hiện hành của chế độ offset, vừa đếm tổng vừa `LIMIT 20 OFFSET :offset`
- `offset_no_count`: `ORDER BY updated_at DESC, id DESC LIMIT 21 OFFSET :offset`, bỏ đếm tổng nhưng giữ `OFFSET`
- `cursor_has_next`: keyset `(updated_at, id) < (:cursorUpdatedAt, :cursorId) ORDER BY updated_at DESC, id DESC LIMIT 21`, bỏ cả `count(*)` lẫn `OFFSET`
- `count_only`: `SELECT count(*) FROM diagrams WHERE <predicate>` chạy riêng để bóc tách chi phí đếm

## 2. Kết quả đo

Số liệu trích từ [`docs/performance/cursor/results.csv`](performance/cursor/results.csv) và [`docs/performance/cursor/explain-plans.txt`](performance/cursor/explain-plans.txt). Median và P95 JDBC đo end-to-end từ JVM qua TCP loopback tới Docker trên macOS, trong khi `Exec Time PG` và `Shared Hits` phản ánh trực tiếp thời gian xử lý và số block đọc bên trong PostgreSQL.

### Bảng 1 - Trang đầu và trang sâu trên owner và public

| Kịch bản | Offset | Phase | Median JDBC ms | P95 JDBC ms | Exec Time PG ms | Shared Hits | Ghi chú kế hoạch thực thi |
|---|---:|---|---:|---:|---:|---:|---|
| `owner_first_page` | 0 | `offset_with_count` | 7.565 | 14.840 | 2.760 | 258 | `Index Only Scan` đếm 20.000 dòng tốn 254 hits + `Index Scan` tốn 4 hits |
| `owner_first_page` | 0 | `offset_no_count` | 4.575 | 21.115 | 0.085 | 4 | `Index Scan` trên `idx_diagrams_owner_updated_id` |
| `owner_first_page` | 0 | `cursor_has_next` | 1.854 | 6.788 | 0.023 | 4 | `Index Scan` trên `idx_diagrams_owner_updated_id`, giảm 64.5x hits |
| `owner_first_page` | 0 | `count_only` | 1.530 | 3.171 | 2.125 | 254 | `Index Only Scan` với `Heap Fetches: 0` |
| `owner_deep_page_10k` | 10.000 | `offset_with_count` | 3.534 | 11.982 | 4.706 | 821 | Đếm tốn 254 hits + `Index Scan` bỏ qua 10.020 dòng tốn 567 hits |
| `owner_deep_page_10k` | 10.000 | `offset_no_count` | 1.682 | 20.316 | 1.566 | 567 | `Index Scan` duyệt 10.021 dòng |
| `owner_deep_page_10k` | 10.000 | `cursor_has_next` | 0.582 | 6.661 | 0.028 | 4 | Seek trực tiếp theo cặp khóa, giảm 205.25x hits |
| `owner_deep_page_10k` | 10.000 | `count_only` | 1.452 | 5.467 | 2.011 | 254 | `Index Only Scan` cho 20.000 dòng |
| `owner_deep_page_19k` | 19.000 | `offset_with_count` | 4.640 | 21.960 | 17.091 | 1.893 | Đếm tốn 254 hits + chuyển sang `Seq Scan` 100.000 dòng và `Sort` tốn 1.639 hits |
| `owner_deep_page_19k` | 19.000 | `offset_no_count` | 5.053 | 8.237 | 60.168 | 1.639 | `Seq Scan` loại 80.000 dòng và `Sort` 19.021 dòng |
| `owner_deep_page_19k` | 19.000 | `cursor_has_next` | 1.721 | 3.946 | 0.026 | 4 | Giữ `Index Scan`, giảm 473.25x hits so với `offset_with_count` |
| `owner_deep_page_19k` | 19.000 | `count_only` | 1.440 | 3.256 | 2.330 | 254 | `Index Only Scan` |
| `owner_empty_page` | 20.000 | `offset_with_count` | 3.525 | 9.764 | 21.264 | 1.893 | Trả 0 dòng nhưng vẫn đếm và `Seq Scan` + `Sort` 20.000 dòng |
| `owner_empty_page` | 20.000 | `offset_no_count` | 2.283 | 5.960 | 13.119 | 1.639 | `Seq Scan` và `Sort` 20.000 dòng trước khi trả rỗng |
| `owner_empty_page` | 20.000 | `cursor_has_next` | 0.361 | 6.097 | 0.017 | 3 | `Index Scan` dừng ngay, giảm 631x hits và 9.76x median JDBC |
| `owner_empty_page` | 20.000 | `count_only` | 1.389 | 2.564 | 2.388 | 254 | `Index Only Scan` |
| `public_first_page` | 0 | `offset_with_count` | 3.807 | 12.471 | 1.047 | 97 | Đếm partial index tốn 91 hits + trang 1 tốn 6 hits |
| `public_first_page` | 0 | `offset_no_count` | 0.431 | 13.840 | 0.019 | 6 | `Index Scan` trên partial index `idx_diagrams_public_updated_id` |
| `public_first_page` | 0 | `cursor_has_next` | 0.400 | 2.433 | 0.019 | 6 | `Index Scan` trên partial index, giảm 16.17x hits và 9.52x median JDBC |
| `public_first_page` | 0 | `count_only` | 0.703 | 0.845 | 1.204 | 91 | `Index Only Scan` cho 10.000 dòng |
| `public_deep_page_5k` | 5.000 | `offset_with_count` | 1.426 | 5.672 | 1.789 | 961 | Đếm tốn 91 hits + `Index Scan` bỏ qua 5.020 dòng tốn 870 hits |
| `public_deep_page_5k` | 5.000 | `offset_no_count` | 0.950 | 1.145 | 1.027 | 870 | `Index Scan` duyệt 5.021 dòng |
| `public_deep_page_5k` | 5.000 | `cursor_has_next` | 0.366 | 0.520 | 0.020 | 7 | `Index Scan` trên partial index, giảm 137.29x hits và 3.90x median JDBC |
| `public_deep_page_5k` | 5.000 | `count_only` | 0.758 | 0.846 | 1.317 | 91 | `Index Only Scan` |

### Bảng 2 - Lọc theo diagram_type và tìm kiếm tên qua pg_trgm

| Kịch bản | Offset | Phase | Median JDBC ms | P95 JDBC ms | Exec Time PG ms | Shared Hits | Ghi chú kế hoạch thực thi |
|---|---:|---|---:|---:|---:|---:|---|
| `owner_type_first_page` | 0 | `offset_with_count` | 1.410 | 33.493 | 1.532 | 156 | Đếm 10.000 dòng tốn 152 hits + trang 1 tốn 4 hits |
| `owner_type_first_page` | 0 | `offset_no_count` | 0.885 | 4.464 | 0.112 | 4 | `Index Scan` trên `idx_diagrams_owner_type_updated_id` |
| `owner_type_first_page` | 0 | `cursor_has_next` | 0.442 | 1.593 | 0.029 | 4 | `Index Scan`, giảm 39x hits và 3.19x median JDBC |
| `owner_type_first_page` | 0 | `count_only` | 1.401 | 2.345 | 1.281 | 152 | `Index Only Scan` |
| `owner_type_deep_page_5k` | 5.000 | `offset_with_count` | 4.744 | 9.311 | 14.880 | 630 | Đếm tốn 152 hits + chuyển `Bitmap Heap Scan` và `Sort` 1.791 kB tốn 478 hits |
| `owner_type_deep_page_5k` | 5.000 | `offset_no_count` | 3.869 | 7.021 | 4.274 | 478 | `Bitmap Index Scan` + `Bitmap Heap Scan` 10.000 dòng + `Sort` |
| `owner_type_deep_page_5k` | 5.000 | `cursor_has_next` | 0.386 | 0.471 | 0.020 | 4 | Giữ `Index Scan`, giảm 157.5x hits và 12.29x median JDBC |
| `owner_type_deep_page_5k` | 5.000 | `count_only` | 1.041 | 1.184 | 1.286 | 152 | `Index Only Scan` |
| `owner_title_first_page` | 0 | `offset_with_count` | 1.967 | 2.770 | 1.626 | 1.998 | `WITH filtered` chạy `Bitmap Heap Scan` GIN 2 lần: 999 + 999 hits |
| `owner_title_first_page` | 0 | `offset_no_count` | 1.079 | 1.744 | 0.775 | 999 | `Bitmap Index/Heap Scan` 990 heap blocks + `top-N heapsort` |
| `owner_title_first_page` | 0 | `cursor_has_next` | 1.193 | 1.646 | 1.185 | 999 | Giống `offset_no_count`, giảm 2x hits so với `offset_with_count` |
| `owner_title_first_page` | 0 | `count_only` | 1.119 | 4.780 | 1.179 | 999 | `Bitmap Heap Scan` 990 heap blocks |
| `owner_title_deep_page_150` | 150 | `offset_with_count` | 2.668 | 5.309 | 1.754 | 1.998 | Chạy `Bitmap Heap Scan` 2 lần: 999 + 999 hits |
| `owner_title_deep_page_150` | 150 | `offset_no_count` | 1.039 | 1.193 | 0.739 | 999 | `Bitmap Heap Scan` 198 dòng + `Sort` 171 dòng |
| `owner_title_deep_page_150` | 150 | `cursor_has_next` | 1.028 | 1.486 | 0.907 | 999 | `Bitmap Heap Scan` lọc còn 48 dòng sau cursor + `top-N heapsort`, giảm 2x hits |
| `owner_title_deep_page_150` | 150 | `count_only` | 1.268 | 2.035 | 0.875 | 999 | `Bitmap Heap Scan` |
| `owner_type_title_first` | 0 | `offset_with_count` | 2.018 | 2.779 | 1.499 | 1.998 | `Bitmap Heap Scan` 2 lần: 999 + 999 hits |
| `owner_type_title_first` | 0 | `offset_no_count` | 1.367 | 3.429 | 2.809 | 999 | `Bitmap Heap Scan` + `top-N heapsort` cho 99 dòng sau filter |
| `owner_type_title_first` | 0 | `cursor_has_next` | 1.403 | 4.511 | 0.836 | 999 | Giống `offset_no_count`, giảm 2x hits so với `offset_with_count` |
| `owner_type_title_first` | 0 | `count_only` | 1.134 | 1.458 | 0.835 | 999 | `Bitmap Heap Scan` |
| `owner_no_match` | 0 | `offset_with_count` | 0.285 | 0.500 | 0.050 | 38 | `Bitmap Index Scan` trả 0 kết quả thực hiện 2 lần: 19 + 19 hits |
| `owner_no_match` | 0 | `offset_no_count` | 0.261 | 0.490 | 0.026 | 19 | `Bitmap Index Scan` trả 0 dòng |
| `owner_no_match` | 0 | `cursor_has_next` | 0.210 | 0.361 | 0.014 | 19 | `Bitmap Index Scan` 1 lần, giảm 2x hits |
| `owner_no_match` | 0 | `count_only` | 0.196 | 0.229 | 0.011 | 19 | `Bitmap Index Scan` |

## 3. Phân tích từ EXPLAIN ANALYZE

### 3.1. Chi phí cố định của `count(*)`

Tổng shared hits của `offset_with_count` bằng đúng tổng `count_only` cộng `offset_no_count` trên toàn bộ 12 kịch bản:

- `owner_first_page`: `254 + 4 = 258`, thao tác đếm chiếm 98.45% tổng block đọc
- `public_first_page`: `91 + 6 = 97`, thao tác đếm chiếm 93.81% tổng block đọc
- `owner_type_first_page`: `152 + 4 = 156`, thao tác đếm chiếm 97.44% tổng block đọc
- `owner_title_first_page`: `999 + 999 = 1.998`, thao tác đếm làm gấp đôi công việc `Bitmap Heap Scan`

Ngay tại trang đầu tiên chưa có `OFFSET`, `count(*)` vẫn buộc PostgreSQL duyệt hết chỉ mục bằng `Index Only Scan` hoặc lặp lại toàn bộ `Bitmap Heap Scan` khi tìm theo `pg_trgm`. Khi dùng chế độ cursor với `LIMIT size + 1`, endpoint xác định `hasNext` từ dòng thứ `size + 1` nên bỏ được toàn bộ chi phí đếm này.

### 3.2. Suy giảm tuyến tính và chuyển kế hoạch sang `Seq Scan` khi `OFFSET` sâu

- Ở `owner_deep_page_10k` và `public_deep_page_5k`, PostgreSQL còn dùng `Index Scan` trên B-tree nhưng phải đọc và bỏ qua `10.020` hoặc `5.020` dòng đầu, tốn lần lượt `567` và `870` shared hits trước khi cộng thêm phần `count(*)`.
- Tới `owner_deep_page_19k` và `owner_empty_page`, planner ước lượng chi phí `Index Scan` qua gần 20.000 mục vượt chi phí đọc tuần tự, nên bỏ chỉ mục để chạy `Seq Scan on diagrams` loại `80.000` dòng rồi `Sort` trên bộ nhớ `3.398 kB`. `Execution Time` bên trong PostgreSQL tăng lên `60.168 ms` ở `offset_no_count` và `21.264 ms` ở trang rỗng dù trả về 0 dòng.
- Tới `owner_type_deep_page_5k`, nhánh `OFFSET` chuyển từ `Index Scan` sang `Bitmap Heap Scan` trên `10.000` dòng `UML` kèm `Sort` `1.791 kB`, `Execution Time` đạt `14.880 ms` và `630` hits.
- Với các truy vấn dùng B-tree ở trên, `cursor_has_next` đặt trực tiếp điều kiện hàng `(updated_at, id) < (:cursorUpdatedAt, :cursorId)` khớp thứ tự index V6 nên duy trì hằng số `3` đến `7` shared hits và `0.017 ms` đến `0.029 ms` `Execution Time` ở mọi độ sâu trang.

### 3.3. Trường hợp tìm kiếm tên qua `pg_trgm`

Ở `owner_title_first_page`, `owner_title_deep_page_150` và `owner_type_title_first`, `cursor_has_next` và `offset_no_count` cùng tiêu tốn `999` shared hits với `Execution Time` quanh `0.74 ms` đến `1.19 ms`. Nguyên nhân là chỉ mục GIN `idx_diagrams_title_upper_trgm` trả về bitmap TID không xếp theo `updated_at DESC, id DESC`, buộc PostgreSQL phải `Bitmap Heap Scan` toàn bộ `990` block ứng viên rồi `Sort` bằng `top-N heapsort`. Lợi ích thực tế của `cursor_has_next` ở nhóm tìm kiếm tên đến từ việc bỏ `count(*)`, cắt một nửa số block phải đọc từ `1.998` xuống `999` hits, và từ `38` xuống `19` hits ở `owner_no_match`.

## 4. Lựa chọn chế độ phân trang cho API

| Trường hợp sử dụng | Chế độ API | Cơ sở lựa chọn |
|---|---|---|
| Cuộn trang tuần tự, tải thêm, danh sách lớn | `pagination=cursor` hoặc `cursor` | Bỏ `count(*)` và `OFFSET`, giữ I/O B-tree ở mức 3 đến 7 hits mỗi trang và không lệch bản ghi khi có dữ liệu mới |
| Cần tổng số trang hoặc nhảy tới trang bất kỳ | `page` và `size` | Cung cấp `totalElements` và `totalPages` cho client cũ, phù hợp tập dữ liệu nhỏ nơi chi phí đếm và `OFFSET` chấp nhận được |
| Tìm kiếm theo tên `title` | `pagination=cursor` kèm `title` | Giảm 50% buffer hits so với `offset_with_count` nhờ bỏ `Bitmap Heap Scan` lần hai của `count(*)` |
