# Hướng dẫn giám sát hệ thống với Prometheus, Grafana và Actuator

Tài liệu này hướng dẫn cách truy cập, bảo mật và đọc các chỉ số giám sát hiệu năng của DiagramIO khi kiểm thử tải và theo dõi sự cố.

## 1. Kiến trúc giám sát

DiagramIO dùng Spring Boot Actuator kết hợp Micrometer và Prometheus registry:

- Health check và probes tại `/api/v1/health`, `/actuator/health/liveness` và `/actuator/health/readiness`. Endpoint `/api/v1/health` tổng hợp trạng thái CSDL chính và các phụ thuộc hạ tầng, cache kết quả mặc định 2 giây và giới hạn timeout mỗi kiểm tra 1 giây.
- Prometheus scrape endpoint tại `/actuator/prometheus` theo định dạng OpenMetrics.
- Hạ tầng Compose trong `deploy/multi-instance/compose.yml` chạy sẵn Prometheus ở cổng `9090` và Grafana ở cổng `3001` với dashboard **DiagramIO - Resilience & Monitoring**.

Ba nhóm chỉ số chính được thu thập gồm thời gian phản hồi theo phân vị P50, P90, P95, P99; tỷ lệ lỗi theo mã HTTP 2xx, 4xx, 429, 5xx; trạng thái connection pool HikariCP; và các chỉ số Resilience4j cho Circuit Breaker, Bulkhead và Retry.

## 2. Bảo mật endpoint giám sát

`MonitoringSecurityFilter` kiểm soát toàn bộ đường dẫn dưới `/actuator/**`:

- `/actuator/health`, `/actuator/health/liveness` và `/actuator/health/readiness` mở công khai cho Docker và bộ cân bằng tải kiểm tra.
- `/actuator/prometheus` và `/actuator/metrics` chỉ mở cho IP loopback khi bật `monitoring.allow-local: true` ở dev, hoặc request gửi kèm header `X-Monitoring-Token: <MONITORING_SECRET_TOKEN>` hay `Authorization: Bearer <MONITORING_SECRET_TOKEN>`. Trong Compose nhiều instance và profile `prod`, `monitoring.allow-local` tắt về `false`.
- Request thiếu quyền nhận HTTP `403 Forbidden` theo cấu trúc JSON `ErrorResponse`.

```bash
curl -H "X-Monitoring-Token: monitoring-secret-token-32chars-ok" http://localhost:8080/actuator/prometheus
curl -H "Authorization: Bearer monitoring-secret-token-32chars-ok" http://localhost:8080/actuator/prometheus
```

## 3. Các chỉ số và truy vấn PromQL

### 3.1. Thời gian phản hồi HTTP

| Chỉ số | Ý nghĩa |
|---|---|
| `http_server_requests_seconds_count` | Tổng số request đã xử lý |
| `http_server_requests_seconds_sum` | Tổng thời gian xử lý tích lũy theo giây |
| `http_server_requests_seconds_max` | Thời gian phản hồi lớn nhất trong cửa sổ đo |
| `http_server_requests_seconds_bucket` | Phân bố thời gian phản hồi theo các mốc SLA |

P95 latency theo từng API:

```promql
histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))
```

P99 latency toàn dịch vụ:

```promql
histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[1m])))
```

Throughput theo endpoint và method:

```promql
sum by (uri, method) (rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[1m]))
```

### 3.2. Tỷ lệ lỗi và giới hạn tần suất

Hệ thống gắn tag `status` và `outcome` cho mỗi HTTP response.

Tỷ lệ lỗi 5xx tính theo phần trăm:

```promql
(sum(rate(http_server_requests_seconds_count{status=~"5..",uri!~"/actuator.*"}[1m])) or vector(0))
/
sum(rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[1m])) * 100
```

Tần suất request bị chặn bởi throttling hoặc auth rate limit với HTTP 429:

```promql
sum by (uri) (rate(http_server_requests_seconds_count{status="429"}[1m]))
```

Tần suất request bị shed tải hoặc fail-fast với HTTP 503:

```promql
sum by (uri) (rate(http_server_requests_seconds_count{status="503"}[1m]))
```

### 3.3. Connection pool HikariCP

| Chỉ số | Mô tả |
|---|---|
| `hikaricp_connections_active` | Số kết nối đang chạy truy vấn |
| `hikaricp_connections_idle` | Số kết nối rảnh trong pool |
| `hikaricp_connections_pending` | Số luồng đang chờ mượn kết nối |
| `hikaricp_connections_timeout_total` | Tổng số lần timeout khi chờ kết nối |
| `hikaricp_connections_acquire_seconds_max` | Thời gian chờ mượn kết nối lâu nhất |

Tỷ lệ dùng connection pool tính theo phần trăm:

```promql
hikaricp_connections_active / (hikaricp_connections_active + hikaricp_connections_idle) * 100
```

### 3.4. Resilience4j: Circuit Breaker, Bulkhead và Retry

| Chỉ số | Mô tả |
|---|---|
| `resilience4j_circuitbreaker_state` | Trạng thái hiện tại `closed`, `open` hoặc `half_open` bằng `1` |
| `resilience4j_circuitbreaker_calls_seconds_count` | Số lượt gọi qua Circuit Breaker theo `kind` |
| `resilience4j_bulkhead_available_concurrent_calls` | Số permit còn trống của khoang `bcrypt` và `diagramWrite` |
| `resilience4j_bulkhead_max_allowed_concurrent_calls` | Giới hạn permit tối đa của mỗi khoang |
| `resilience4j_retry_calls_total` | Tổng số lượt chạy qua Retry theo kết quả |

Theo dõi chuyển trạng thái Circuit Breaker khi chạy Chaos Test:

```promql
resilience4j_circuitbreaker_state{state=~"closed|open|half_open"}
```

Theo dõi độ bão hòa của khoang Bulkhead:

```promql
resilience4j_bulkhead_available_concurrent_calls
```

## 4. Cấu hình scrape trong Prometheus

File mẫu đang dùng trong `deploy/multi-instance/monitoring/prometheus.yml`:

```yaml
global:
  scrape_interval: 5s
  evaluation_interval: 5s

scrape_configs:
  - job_name: diagramio-backend
    metrics_path: /actuator/prometheus
    authorization:
      type: Bearer
      credentials_file: /tmp/monitoring_token
    static_configs:
      - targets:
          - backend-command:8080
          - backend-query:8080
        labels:
          service: diagramio
```
