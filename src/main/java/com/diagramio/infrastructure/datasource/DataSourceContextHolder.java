package com.diagramio.infrastructure.datasource;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Ngữ cảnh theo luồng (ThreadLocal) cho phép ép truy vấn đọc đi thẳng về PostgreSQL Primary
 * (ví dụ: đọc ngay sau ghi / read-your-own-writes hoặc đọc trạng thái export job vừa tạo)
 * để tránh độ trễ đồng bộ (replication lag) của Read Replica.
 *
 * <p>Hỗ trợ lồng nhau an toàn thông qua bộ đếm độ sâu; luôn dọn sạch ThreadLocal khi về 0.
 */
public final class DataSourceContextHolder {

    private static final ThreadLocal<Integer> FORCE_PRIMARY_DEPTH = new ThreadLocal<>();

    private DataSourceContextHolder() {
    }

    /** Tăng bộ đếm ép dùng Primary cho luồng hiện tại. */
    public static void forcePrimary() {
        Integer current = FORCE_PRIMARY_DEPTH.get();
        FORCE_PRIMARY_DEPTH.set(current == null ? 1 : current + 1);
    }

    /** Giảm một mức ép dùng Primary; xóa khỏi ThreadLocal khi không còn mức lồng nào. */
    public static void releaseForcePrimary() {
        Integer current = FORCE_PRIMARY_DEPTH.get();
        if (current == null || current <= 1) {
            FORCE_PRIMARY_DEPTH.remove();
        } else {
            FORCE_PRIMARY_DEPTH.set(current - 1);
        }
    }

    /** Xóa toàn bộ trạng thái định tuyến của luồng hiện tại (dùng ở biên HTTP filter). */
    public static void clear() {
        FORCE_PRIMARY_DEPTH.remove();
    }

    /** Trả về {@code true} nếu luồng hiện tại đang được ép đọc/ghi trên Primary. */
    public static boolean isForcePrimary() {
        Integer current = FORCE_PRIMARY_DEPTH.get();
        return current != null && current > 0;
    }

    /** Thực thi tác vụ có giá trị trả về trên Primary và tự động khôi phục trạng thái cũ. */
    public static <T> T executeOnPrimary(Supplier<T> action) {
        Objects.requireNonNull(action, "action must not be null");
        forcePrimary();
        try {
            return action.get();
        } finally {
            releaseForcePrimary();
        }
    }

    /** Thực thi tác vụ không trả về trên Primary và tự động khôi phục trạng thái cũ. */
    public static void runOnPrimary(Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        forcePrimary();
        try {
            action.run();
        } finally {
            releaseForcePrimary();
        }
    }
}
