package com.diagramio.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("app.http")
public record HttpBodyProperties(DataSize maxRequestBodySize) {
    public HttpBodyProperties {
        if (maxRequestBodySize == null) maxRequestBodySize = DataSize.ofMegabytes(8);
        if (maxRequestBodySize.toBytes() <= 0) {
            throw new IllegalArgumentException("app.http.max-request-body-size must be positive");
        }
    }
}
