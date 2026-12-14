package com.diagramio.config;

import com.diagramio.domain.DependencyHealthCheck;
import com.diagramio.domain.export.*;
import com.diagramio.infrastructure.export.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name="export.async.enabled",havingValue="true")
public class AsyncExportRuntimeConfig {
    @Bean(destroyMethod="close") public ExportStreamClient exportStreamClient(AsyncExportProperties p) {return new ExportStreamClient(p);}
    @Bean(destroyMethod="close") public AsyncExportRuntime asyncExportRuntime(JdbcExportJobRepository jobs,ExportStreamClient queue,
            ExportRenderer renderer,ExportStorage storage,AsyncExportProperties p,MeterRegistry meters) {
        return new AsyncExportRuntime(jobs,queue,renderer,storage,p,meters);
    }
    @Bean public DependencyHealthCheck exportQueueHealth(ExportStreamClient queue) {
        return new DependencyHealthCheck() {
            public String name(){return "redisQueue";} public boolean isUp(){return queue.healthy();} public boolean critical(){return false;}
        };
    }
}
