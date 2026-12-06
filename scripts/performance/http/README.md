# Đo HTTP danh sách sơ đồ trước/sau V6

**Chạy trên Kaggle:** import `Kaggle-DiagramListing.ipynb`, gắn
`kaggle_sources.zip` làm Input, bật Internet và chọn CPU (Accelerator None).
Notebook nhúng seed và Locust, build hai source snapshot trong ZIP rồi chạy
PostgreSQL/Java trực tiếp. Không dùng Docker trên Kaggle. Các bước bên dưới
dành cho PowerShell/Docker cục bộ.

Bộ này đo riêng tác dụng index V6: `88fed65` (trước) và `41ab062` (sau).
Cả hai bản đã có truy vấn metadata một SQL. Không dùng kết quả này để kết luận
toàn bộ cải tiến từ baseline pha 1 tăng tốc bao nhiêu.

Chạy lệnh PowerShell từ thư mục repository DiagramIO. Cần Git, tar, Docker
Compose v2 hỗ trợ `up --wait` và Python 3.12/3.13. Bộ mẫu chưa có kết quả đo HTTP;
cần chạy trên máy có các công cụ này. Không sửa migration hoặc dữ liệu ứng dụng
đang dùng: compose riêng không dùng volume/container của compose ở root.

## 1. Chuẩn bị công cụ và hai image

```powershell
$bench = Join-Path (Get-Location).Path 'scripts/performance/http'
$compose = Join-Path $bench 'compose.yml'
python -m venv "$bench/.venv"
$py = Join-Path $bench '.venv/Scripts/python.exe'
& $py -m pip install 'locust==2.47.0'
New-Item -ItemType Directory -Force "$bench/sources/before", "$bench/sources/after", "$bench/results"

git archive --format=tar --output="$bench/sources/before.tar" 88fed65
if ($LASTEXITCODE -ne 0) { throw 'Export before failed' }
git archive --format=tar --output="$bench/sources/after.tar" 41ab062
if ($LASTEXITCODE -ne 0) { throw 'Export after failed' }
tar -xf "$bench/sources/before.tar" -C "$bench/sources/before"
tar -xf "$bench/sources/after.tar" -C "$bench/sources/after"
docker build -t diagramio-http-before "$bench/sources/before"
if ($LASTEXITCODE -ne 0) { throw 'Build before failed' }
docker build -t diagramio-http-after "$bench/sources/after"
if ($LASTEXITCODE -ne 0) { throw 'Build after failed' }
```

Archive lấy đúng nội dung commit, không chuyển branch hiện tại. Ghi lại phiên bản
Docker, Python, Locust và image ID đã dùng; hai lượt dùng cùng PostgreSQL image ID.
Compose cố định 2 CPU/2 GiB mỗi app và DB, pool 5, heap 1 GiB, cache và gzip tắt
ở cả hai bản. Đây là cấu hình thí nghiệm để tách tác dụng index.

## 2. Khởi động bản trước và seed một lần

```powershell
$phase = 'before'
$project = "diagramio-http-$phase"
$env:BENCH_IMAGE = "diagramio-http-$phase"
$env:BENCH_PORT = '18080'
$baseUrl = "http://127.0.0.1:$env:BENCH_PORT"
docker compose -p $project -f $compose up -d --wait
if ($LASTEXITCODE -ne 0) { throw 'Stack is not healthy; inspect compose logs' }
Get-Content -LiteralPath "$bench/seed.sql" -Raw | docker compose -p $project -f $compose exec -T postgres psql -U bench -d diagramio_http_bench
if ($LASTEXITCODE -ne 0) { throw 'Seed failed' }
```

Seed phải in: **100000 diagrams, 10000 public_diagrams, 20000 owner_diagrams**.
Có 100 tài khoản; phần đo xác thực dùng tài khoản mẫu có 20.000 sơ đồ.
ID, tên, nội dung và thời gian cố định giống nhau giữa hai DB. Mỗi `data` chứa
label 8192 ký tự tổng hợp, dễ nén; không coi đây là phân bố JSON thực tế.
Các timestamp có trùng nhau để kiểm tra thứ tự phụ theo ID.

Chỉ seed lần đầu cho mỗi project. Script từ chối nếu bảng diagrams đã có dữ liệu.
Các lần đo lại dùng nguyên dataset, không chạy seed lại. Bài đo chỉ GET nên dữ liệu
không thay đổi trong lúc đo; refresh token được tạo bởi bước đăng nhập nằm ngoài phép đo.

## 3. Chạy thử một kịch bản

```powershell
$loginBody = @{ email = 'uet@gmail.com'; password = 'uet123456' } | ConvertTo-Json
$login = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/v1/auth/login" -ContentType 'application/json' -Body $loginBody
$env:BENCH_TOKEN = $login.accessToken
$env:BENCH_CASE = 'owner'
& $py -m locust -f "$bench/locustfile.py" --host $baseUrl --headless -u 1 -r 1 -t 10s --only-summary
if ($LASTEXITCODE -ne 0) { throw 'Smoke run failed; fix before measuring' }
```

Token không được in vào log hoặc lưu vào báo cáo. Token có hạn 15 phút: đăng nhập
lại trước mỗi lượt warm-up + đo, không đăng nhập trong vòng lặp request hoặc từng
virtual user. Nếu gặp 401, 429 hoặc sai response thì xử lý trước khi báo hiệu năng.
Public scenario không gửi Authorization.

## 4. Warm-up và đo thật

Ví dụ kịch bản `owner`, 50 người dùng, lần lặp 1. Lặp lại bước đăng nhập ở trên
để có token mới trước cặp warm-up + đo.

```powershell
$users = 50
$run = 1
$env:BENCH_CASE = 'owner'
$resultName = 'results/{0}-{1}-u{2}-r{3}' -f $phase, $env:BENCH_CASE, $users, $run
$prefix = Join-Path $bench $resultName

& $py -m locust -f "$bench/locustfile.py" --host $baseUrl --headless -u $users -r 10 -t 60s --stop-timeout 35 --only-summary
if ($LASTEXITCODE -ne 0) { throw 'Warm-up failed' }

& $py -m locust -f "$bench/locustfile.py" --host $baseUrl --headless -u $users -r 10 -t 180s --reset-stats --stop-timeout 35 --csv $prefix --csv-full-history --html "$prefix.html" --only-summary
if ($LASTEXITCODE -ne 0) { throw 'Measurement contains failures; inspect failure CSV' }
```

Warm-up riêng không xuất vào CSV kết quả. `--reset-stats` xóa số liệu sau khi
spawn đủ người dùng; `-t` tính từ khi bắt đầu nên thời gian đo sau ramp-up ngắn
hơn 180 giây. `--stop-timeout` cho request đang chạy thời gian hoàn thành.
Đây là tải closed-loop tối đa, không có think time; RPS là thông lượng quan sát
ở mức concurrency đã chọn, không phải thông lượng tối đa tuyệt đối.

Locust kiểm tra HTTP 200, total/page/size, số dòng, quyền owner/public, bộ lọc,
thứ tự và không chứa `data`. Response sai được tính là failure dù HTTP trả 200.
Test không thay thế kiểm thử tích hợp kiểm tra chính xác mọi ID giữa các trang.

## 5. Chạy bản sau theo cùng quy trình

Dừng bản trước để hai stack không tranh CPU/RAM:

```powershell
docker compose -p $project -f $compose stop
$phase = 'after'
$project = "diagramio-http-$phase"
$env:BENCH_IMAGE = "diagramio-http-$phase"
$env:BENCH_PORT = '18081'
$baseUrl = "http://127.0.0.1:$env:BENCH_PORT"
docker compose -p $project -f $compose up -d --wait
if ($LASTEXITCODE -ne 0) { throw 'Stack is not healthy' }
Get-Content -LiteralPath "$bench/seed.sql" -Raw | docker compose -p $project -f $compose exec -T postgres psql -U bench -d diagramio_http_bench
if ($LASTEXITCODE -ne 0) { throw 'Seed failed' }
```

Lặp bước 3 và 4 với cùng case/users/run. Seed chỉ chạy một lần cho project after.
Các lần quay lại before/after chỉ đặt lại biến phase/project/image/port/baseUrl,
`up -d --wait`, đăng nhập, warm-up rồi đo; không seed lại.

## 6. Ma trận thực nghiệm và báo cáo

| BENCH_CASE | Yêu cầu | Tổng kỳ vọng |
|---|---|---:|
| owner | Danh sách cá nhân, trang 0 | 20000 |
| owner_type | Lọc UML | 10000 |
| owner_title | Tìm `needle` | 206 |
| owner_type_title | UML + `needle` | 103 |
| public | Danh sách công khai, không token | 10000 |
| deep | Cá nhân, page=500, size=20 | 20000 |
| empty | Cá nhân, page=2000, size=20 | 20000, content rỗng |

Bắt đầu với owner, 10 users để xác nhận quy trình. Sau đó mỗi case chạy 10/50/100
users, mỗi cấu hình lặp ít nhất 3 lần cho cả hai bản. Có thể luân phiên thứ tự
before/after giữa các lần để giảm ảnh hưởng thứ tự chạy. Mỗi lượt warm-up 60s,
đo 180s nên toàn bộ ma trận mất vài giờ; hoàn thành smoke trước khi chạy toàn bộ.

Trong terminal khác dùng `docker stats` theo dõi app và DB. Ghi cấu hình máy,
giới hạn Docker Desktop và CPU máy chạy Locust. Nếu Locust cảnh báo CPU hoặc
máy phát tải bão hòa, dùng máy phát tải riêng và đo lại cả hai bản với cùng cách
triển khai. Nếu chạy cùng máy, ghi rõ kết quả là phép so sánh cục bộ có tranh tài nguyên.

Mở `<prefix>_stats.csv`: lấy Request Count, Failure Count, Requests/s, 50%, 95%,
99% của dòng kịch bản. Tỷ lệ lỗi = Failure Count / Request Count * 100%.
Kiểm tra `_failures.csv` và lịch sử, không chỉ nhìn dòng Aggregated.

| Case | Users | Lần | Commit | RPS | p50 ms | p95 ms | p99 ms | Lỗi % |
|---|---:|---:|---|---:|---:|---:|---:|---:|
| owner | 50 | 1 | 88fed65 | | | | | |
| owner | 50 | 1 | 41ab062 | | | | | |

Giữ từng lần đo, báo median và khoảng dao động giữa các lần. Không lấy trung
bình các p95 rồi gọi là p95 gộp. Có thể tính giảm độ trễ = (trước - sau)/trước
và tăng RPS = (sau - trước)/trước trên cùng cách tổng hợp.
Giữ cả kịch bản không cải thiện hoặc có lỗi và giải thích trong báo cáo.

Tài liệu Locust: https://docs.locust.io/en/stable/config-options.html
