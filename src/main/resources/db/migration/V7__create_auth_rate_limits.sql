-- Lưu bộ đếm giới hạn tần suất xác thực dùng chung giữa nhiều instance.
CREATE TABLE auth_rate_limits (
    rate_key VARCHAR(255) PRIMARY KEY,
    window_started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    request_count INT NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_auth_rate_limits_expires_at
    ON auth_rate_limits (expires_at);
