package com.diagramio.domain.exception;

/** Object storage (MinIO/S3) tạm thời lỗi hoặc bị tắt khi gọi thao tác lưu/ký URL. */
public class StorageUnavailableException extends ServiceUnavailableException {

    public StorageUnavailableException(String message) {
        super(message);
    }
}
