package com.diagramio.domain;

/**
 * Port kiểm tra trạng thái phụ thuộc hạ tầng như Read Replica, Redis, MinIO cho /api/v1/health.
 * Tầng infrastructure cài đặt interface này và đăng ký thành Spring bean.
 */
public interface DependencyHealthCheck {

    String name();

    boolean isUp();

    /** Phụ thuộc bắt buộc phải UP để dịch vụ trả 200; phụ thuộc có fallback như Read Replica hoặc Redis đặt false. */
    default boolean critical() {
        return true;
    }
}
