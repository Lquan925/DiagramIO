package com.diagramio.domain.exception;

/** Hạ tầng phụ thuộc (object storage...) tạm thời không khả dụng (HTTP 503). */
public class ServiceUnavailableException extends DomainException {

    public ServiceUnavailableException(String message) {
        super(message);
    }
}
