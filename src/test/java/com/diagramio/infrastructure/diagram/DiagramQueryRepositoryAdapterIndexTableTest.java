package com.diagramio.infrastructure.diagram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramPage;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.infrastructure.cache.ReadCache;
import com.diagramio.infrastructure.cache.ReadCacheProperties;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DiagramQueryRepositoryAdapterIndexTableTest {

    private static final UUID OWNER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID DIAGRAM_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant NOW = Instant.parse("2026-12-13T07:00:00Z");

    private DiagramJpaRepository jpaRepository;
    private DiagramMapper mapper;
    private EntityManager entityManager;
    private Query nativeQuery;
    private ReadCache cache;
    private DiagramQueryRepositoryAdapter queryAdapter;

    @BeforeEach
    void setUp() {
        jpaRepository = mock(DiagramJpaRepository.class);
        mapper = new DiagramMapper();
        entityManager = mock(EntityManager.class);
        nativeQuery = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(nativeQuery);
        cache = new ReadCache(
                new ReadCacheProperties(ReadCacheProperties.Mode.LOCAL, 16_384, Duration.ofMinutes(1), 10, Duration.ofMinutes(1)),
                Clock.fixed(NOW, ZoneOffset.UTC),
                () -> 0L);
        queryAdapter = new DiagramQueryRepositoryAdapter(jpaRepository, mapper, entityManager, cache);
    }

    @Test
    void offsetListingsQueryDedicatedDiagramIndexTableWithoutTouchingPrimaryJpaStore() {
        Object[] rowWithTotal = new Object[]{
                DIAGRAM_ID, "Orders Index", "ERD", 3, true, OWNER_ID, OWNER_ID, NOW, NOW, 1L
        };
        when(nativeQuery.getResultList()).thenReturn(List.<Object[]>of(rowWithTotal));

        DiagramPage ownerPage = queryAdapter.findByOwnerId(OWNER_ID, DiagramType.ERD, "Orders", 0, 20);
        DiagramPage publicPage = queryAdapter.findPublicDiagrams(0, 20);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(entityManager, org.mockito.Mockito.times(2)).createNativeQuery(sqlCaptor.capture());
        for (String sql : sqlCaptor.getAllValues()) {
            assertThat(sql)
                    .contains("FROM {h-schema}diagram_index")
                    .doesNotContain("FROM {h-schema}diagrams")
                    .doesNotContainPattern("\\bdata\\b");
        }
        assertThat(ownerPage.content()).hasSize(1);
        assertThat(ownerPage.content().getFirst().id()).isEqualTo(DIAGRAM_ID);
        assertThat(publicPage.totalElements()).isEqualTo(1L);
        verifyNoInteractions(jpaRepository);
    }

    @Test
    void cursorListingsQueryDedicatedDiagramIndexTableWithoutTouchingPrimaryJpaStore() {
        Object[] row = new Object[]{
                DIAGRAM_ID, "Orders Cursor", "UML", 2, true, OWNER_ID, OWNER_ID, NOW, NOW
        };
        when(nativeQuery.getResultList()).thenReturn(List.<Object[]>of(row));

        DiagramCursorPage ownerCursorPage = queryAdapter.findByOwnerIdCursor(OWNER_ID, null, null, null, 10);
        DiagramCursorPage publicCursorPage = queryAdapter.findPublicDiagramsCursor(null, 10);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(entityManager, org.mockito.Mockito.times(2)).createNativeQuery(sqlCaptor.capture());
        for (String sql : sqlCaptor.getAllValues()) {
            assertThat(sql)
                    .contains("FROM {h-schema}diagram_index")
                    .doesNotContain("FROM {h-schema}diagrams")
                    .doesNotContainPattern("\\bdata\\b");
        }
        assertThat(ownerCursorPage.content()).hasSize(1);
        assertThat(publicCursorPage.content()).hasSize(1);
        verifyNoInteractions(jpaRepository);
    }

    @Test
    void detailReadFollowsIdPointerToPrimaryStoreAndCachesPayload() {
        DiagramData payload = DiagramData.of("{\"nodes\":[{\"id\":\"entity-1\"}],\"edges\":[]}");
        Diagram fullDiagram = new Diagram(DIAGRAM_ID, "Full Payload", DiagramType.ERD, payload, 1,
                false, OWNER_ID, OWNER_ID, NOW, NOW);
        when(jpaRepository.findById(DIAGRAM_ID)).thenReturn(Optional.of(mapper.toEntity(fullDiagram)));

        Diagram firstRead = queryAdapter.findById(DIAGRAM_ID).orElseThrow();
        Diagram cachedRead = queryAdapter.findById(DIAGRAM_ID).orElseThrow();

        assertThat(firstRead.getData()).isEqualTo(payload);
        assertThat(cachedRead.getData()).isEqualTo(payload);
        verify(jpaRepository, org.mockito.Mockito.times(1)).findById(DIAGRAM_ID);
        verifyNoInteractions(entityManager);
    }
}
