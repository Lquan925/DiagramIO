package com.diagramio.config;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.diagram.DiagramQueryRepository;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.version.DiagramVersionCommandRepository;
import com.diagramio.domain.version.DiagramVersionCommandService;
import com.diagramio.domain.version.DiagramVersionQueryRepository;
import com.diagramio.domain.version.DiagramVersionQueryService;
import com.diagramio.domain.version.DiagramVersionService;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Lắp ghép các thành phần CQRS (Command Side & Query Side) cho module DiagramVersion. */
@Configuration
public class DiagramVersionConfig {

    @Bean
    public DiagramVersionCommandService diagramVersionCommandService(
            DiagramRepository diagramRepository,
            DiagramVersionCommandRepository versionCommandRepository,
            TransactionRunner transactionRunner,
            ObjectProvider<Clock> clockProvider) {
        DiagramCommandRepository diagramCommandRepository = new DiagramCommandRepository() {
            @Override
            public Diagram save(Diagram diagram) {
                return diagramRepository.save(diagram);
            }

            @Override
            public Optional<Diagram> findById(UUID id) {
                return diagramRepository.findById(id);
            }

            @Override
            public void deleteById(UUID id) {
                diagramRepository.deleteById(id);
            }
        };
        return new DiagramVersionCommandService(
                diagramCommandRepository,
                versionCommandRepository,
                transactionRunner,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public DiagramVersionQueryService diagramVersionQueryService(
            DiagramQueryRepository diagramQueryRepository,
            DiagramVersionQueryRepository versionQueryRepository) {
        return new DiagramVersionQueryService(diagramQueryRepository, versionQueryRepository);
    }

    @Bean
    public DiagramVersionService diagramVersionService(DiagramVersionCommandService commandService,
                                                       DiagramVersionQueryService queryService) {
        return new DiagramVersionService(commandService, queryService);
    }
}
