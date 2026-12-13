package com.diagramio.config;

import com.diagramio.domain.diagram.DiagramCommandRepository;
import com.diagramio.domain.diagram.DiagramCommandService;
import com.diagramio.domain.diagram.DiagramQueryRepository;
import com.diagramio.domain.diagram.DiagramQueryService;
import com.diagramio.domain.diagram.DiagramService;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Lắp ghép các thành phần CQRS (Command Side & Query Side) cho module Diagram. */
@Configuration
public class DiagramConfig {

    @Bean
    public DiagramCommandService diagramCommandService(DiagramCommandRepository commandRepository,
                                                       ObjectProvider<Clock> clockProvider) {
        return new DiagramCommandService(commandRepository, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public DiagramQueryService diagramQueryService(DiagramQueryRepository queryRepository) {
        return new DiagramQueryService(queryRepository);
    }

    @Bean
    public DiagramService diagramService(DiagramCommandService commandService,
                                         DiagramQueryService queryService) {
        return new DiagramService(commandService, queryService);
    }
}
