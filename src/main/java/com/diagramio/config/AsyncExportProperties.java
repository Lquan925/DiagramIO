package com.diagramio.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("export.async")
public record AsyncExportProperties(boolean enabled, boolean publisherEnabled, boolean workerEnabled,
        String queueHost, int queuePort, String passwordFile, int concurrency, int maxAttempts,
        Duration leaseDuration, Duration heartbeat, Duration reclaimIdle, Duration jobTimeout) {
    public AsyncExportProperties {
        queueHost=queueHost==null?"localhost":queueHost; queuePort=queuePort==0?6379:queuePort;
        concurrency=concurrency==0?2:concurrency;maxAttempts=maxAttempts==0?3:maxAttempts;
        leaseDuration=leaseDuration==null?Duration.ofSeconds(15):leaseDuration;
        heartbeat=heartbeat==null?Duration.ofSeconds(4):heartbeat;
        reclaimIdle=reclaimIdle==null?Duration.ofSeconds(20):reclaimIdle;
        jobTimeout=jobTimeout==null?Duration.ofSeconds(60):jobTimeout;
        if(concurrency<1 || maxAttempts<1 || leaseDuration.isNegative() || leaseDuration.isZero()
            || heartbeat.isNegative() || heartbeat.isZero() || heartbeat.multipliedBy(2).compareTo(leaseDuration)>=0
            || reclaimIdle.compareTo(leaseDuration)<0 || jobTimeout.isNegative() || jobTimeout.isZero()) throw new IllegalArgumentException("Invalid export lease/concurrency policy");
    }
}
