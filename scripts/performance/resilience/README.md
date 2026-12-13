# Thực nghiệm 4: Kiểm thử Throttling, Bulkhead và Chaos Circuit Breaker

Thư mục này chứa kịch bản Locust và script chạy tự động cho Thực nghiệm 4 ở giai đoạn cuối:

1. Flood `POST /api/v1/auth/login` vào BCrypt song song với tải đọc sơ đồ tại `GET /api/v1/diagrams/public` và `GET /api/v1/diagrams/{id}`.
2. Dừng container phụ thuộc như `Read Replica` hoặc `MinIO` khi đang có tải để quan sát trạng thái Circuit Breaker chuyển từ `CLOSED` sang `OPEN`, `HALF_OPEN` rồi về `CLOSED` trên Grafana.

## 1. Chuẩn bị

Cài Locust trên Python 3, sau đó bật stack multi-instance kèm Prometheus ở cổng `9090` và Grafana ở cổng `3001`:

```bash
pip install locust

cd deploy/multi-instance
cp .env.example .env   # điền mật khẩu và token thật vào .env
docker compose up -d --build
```

Mở Grafana tại `http://127.0.0.1:3001` và chọn dashboard **DiagramIO - Resilience & Monitoring**.

## 2. Kịch bản A: Kiểm thử Rate Limit 429 và BCrypt Bulkhead 503

Nginx trong `deploy/multi-instance/nginx.conf` luôn ghi đè header `X-Forwarded-For` bằng `$remote_addr`, nên mọi request đi qua Nginx đều mang cùng một IP client và bị rate limit auth chặn bằng HTTP `429` sau 10 lượt mỗi phút.

Để kiểm thử Rate Limit theo IP trả `429` qua Nginx:

```bash
SPOOF_FLOOD_IPS=false USERS=30 RUN_TIME=60s \
  ./scripts/performance/resilience/run-chaos-experiment.sh flood
```

Để ép tải đi thẳng vào khoang `BCryptPasswordHasher` và kiểm chứng cô lập Bulkhead trả `503` nhanh trong khi luồng đọc vẫn trả `200`, chạy Locust trực tiếp trong mạng `diagramio-multi_private` trỏ tới `http://backend-command:8080`, hoặc tạm nâng `RATE_LIMIT_AUTH_MAX_REQUESTS=10000` khi chạy qua Nginx:

```bash
docker run --rm --network diagramio-multi_private \
  -v "$(pwd)/scripts/performance/resilience:/mnt" \
  -e SPOOF_FLOOD_IPS=true -e FLOOD_WEIGHT=5 -e READ_WEIGHT=5 \
  locustio/locust -f /mnt/locustfile.py --headless \
  --host http://backend-command:8080 -u 40 -r 10 -t 90s --only-summary
```

Khi chạy có thể truyền thêm `BENCH_TOKEN=<jwt>` và `DIAGRAM_ID=<uuid>` để đo `GET /api/v1/diagrams/{id}`, hoặc đặt `INCLUDE_HEALTH=true` để kiểm tra cache `/api/v1/health`.

## 3. Kịch bản B: Chaos Test khi dừng Read Replica hoặc MinIO

Chạy để kiểm thử Read Replica, Redis hoặc MinIO:

```bash
CHAOS_SERVICE=postgres-replica CHAOS_WARMUP_SECONDS=20 CHAOS_DOWN_SECONDS=25 RUN_TIME=90s \
  ./scripts/performance/resilience/run-chaos-experiment.sh chaos
```

Trong khoảng thời gian chạy, chụp lại các panel trên Grafana để đưa vào báo cáo: Circuit Breaker State thể hiện đủ bốn pha `closed`, `open`, `half_open`, `closed`; Bulkhead Concurrency Permits cho thấy số permit của `bcrypt` giảm về `0` khi flood mà không kéo luồng đọc xuống; API HTTP Requests Rate by Status giữ nguyên tỷ lệ `200` của luồng đọc trong khi `429` và `503` chỉ phát sinh trên luồng bị flood hoặc lỗi; API HTTP P95 Latency by URI và HikariCP Connection Pool giữ ở mức ổn định.
