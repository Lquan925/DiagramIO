package com.diagramio.config;

import com.diagramio.domain.DependencyHealthCheck;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.export.DiagramDownloadService;
import com.diagramio.domain.export.DiagramObjectStorage;
import com.diagramio.domain.export.ExportJobRepository;
import com.diagramio.domain.export.ExportQueryService;
import com.diagramio.domain.export.ExportRenderer;
import com.diagramio.infrastructure.export.DiagramExportRendererAdapter;
import com.diagramio.infrastructure.export.DisabledExportStorageAdapter;
import com.diagramio.infrastructure.export.JdbcExportJobRepository;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import com.diagramio.infrastructure.export.MinioExportStorageAdapter;
import com.diagramio.infrastructure.export.MinioStorageProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Lắp ghép tầng ACL lưu trữ object, bộ render xuất sơ đồ và dịch vụ Valet Key. */
@Configuration
@EnableConfigurationProperties(MinioStorageProperties.class)
public class ExportConfig {

    @Bean
    @ConditionalOnMissingBean(DiagramAccess.class)
    public DiagramAccess diagramAccess(DiagramRepository diagramRepository) {
        return new DiagramAccess(diagramRepository);
    }

    @Bean
    public ExportRenderer exportRenderer(ObjectMapper objectMapper) {
        return new DiagramExportRendererAdapter(objectMapper);
    }

    @Bean
    @ConditionalOnProperty(name = "storage.minio.enabled", havingValue = "true")
    public MinioExportStorageAdapter minioExportStorageAdapter(MinioStorageProperties properties, Clock clock) {
        return new MinioExportStorageAdapter(properties, clock);
    }

    @Bean
    @ConditionalOnProperty(name = "storage.minio.enabled", havingValue = "true")
    public DependencyHealthCheck minioHealthCheck(MinioExportStorageAdapter adapter) {
        return new DependencyHealthCheck() {
            @Override
            public String name() {
                return "minio";
            }

            @Override
            public boolean isUp() {
                return adapter.isHealthy();
            }

            @Override
            public boolean critical() {
                return false;
            }
        };
    }

    @Bean
    @ConditionalOnProperty(name = "storage.minio.enabled", havingValue = "false", matchIfMissing = true)
    public DisabledExportStorageAdapter disabledExportStorageAdapter() {
        return new DisabledExportStorageAdapter();
    }

    @Bean
    @ConditionalOnMissingBean(ExportJobRepository.class)
    public JdbcExportJobRepository exportJobRepository(DataSource dataSource,
            @Qualifier("primaryDataSource") ObjectProvider<DataSource> primary, ObjectMapper mapper, org.springframework.jdbc.core.JdbcTemplate jdbc) {
        return new JdbcExportJobRepository(primary.getIfAvailable(() -> dataSource),mapper,jdbc,true);
    }

    @Bean
    public DiagramDownloadService diagramDownloadService(DiagramAccess diagramAccess,
                                                         ExportRenderer exportRenderer,
                                                         DiagramObjectStorage objectStorage,
                                                         Clock clock,
                                                         MinioStorageProperties properties) {
        return new DiagramDownloadService(diagramAccess, exportRenderer, objectStorage, clock, properties.presignTtl());
    }

    @Bean
    public ExportQueryService exportQueryService(ExportJobRepository exportJobRepository,
                                                 DiagramAccess diagramAccess,
                                                 DiagramObjectStorage objectStorage,
                                                 Clock clock,
                                                 MinioStorageProperties properties) {
        DiagramAccess exportAccess=exportJobRepository instanceof JdbcExportJobRepository durable
                ? DiagramAccess.usingLookup(durable::findAccessMetadata) : diagramAccess;
        return new ExportQueryService(exportJobRepository, exportAccess, objectStorage, clock, properties.presignTtl());
    }
}
