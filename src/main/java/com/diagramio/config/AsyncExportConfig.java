package com.diagramio.config;

import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.export.*;
import com.diagramio.infrastructure.export.*;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(AsyncExportProperties.class)
public class AsyncExportConfig {
    @Bean public ExportSubmissionService exportSubmissionService(DiagramAccess access,
            org.springframework.beans.factory.ObjectProvider<JdbcExportJobRepository> stores,Clock clock,AsyncExportProperties properties,com.diagramio.domain.TransactionRunner transactions) {
        JdbcExportJobRepository durable=stores.getIfAvailable();
        ExportSubmissionStore store=durable;
        if(durable!=null) access=DiagramAccess.usingLookup(durable::findAccessMetadata);
        if(store==null) {
            if(properties.enabled()) throw new IllegalStateException("Durable export store required");
            store=(job,snapshot,max)->{throw new IllegalStateException("Async export disabled");};
        }
        return new ExportSubmissionService(access,store,clock,properties.maxAttempts(),properties.enabled(),transactions);
    }
}
