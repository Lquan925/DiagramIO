package com.diagramio.infrastructure.diagram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.diagram.DiagramCursor;
import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.infrastructure.cache.ReadCache;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DiagramRepositoryAdapterCursorTest {

    private static final UUID OWNER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Instant TS = Instant.parse("2026-01-02T00:00:00Z");

    private EntityManager entityManager;
    private Query query;
    private DiagramRepositoryAdapter adapter;

    @BeforeEach
    void setUp() {
        entityManager = mock(EntityManager.class);
        query = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        adapter = new DiagramRepositoryAdapter(
                mock(DiagramJpaRepository.class),
                new DiagramMapper(),
                entityManager,
                mock(ReadCache.class)
        );
    }

    @Test
    void firstCursorPageDoesNotUseCountOrOffsetAndSlicesWindow() {
        UUID id1 = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID id2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID id3 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        when(query.getResultList()).thenReturn(List.of(
                row(id1, "Third", TS),
                row(id2, "Second", TS),
                row(id3, "First", TS)
        ));

        DiagramCursorPage page = adapter.findByOwnerIdCursor(OWNER_ID, DiagramType.ERD, "Ord", null, 2);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(entityManager).createNativeQuery(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertThat(sql)
                .doesNotContainIgnoringCase("count(")
                .doesNotContainIgnoringCase("offset")
                .doesNotContainPattern("\\bdata\\b")
                .contains("owner_id = :ownerId")
                .contains("diagram_type = :diagramType")
                .contains("upper(title) LIKE upper(:title)")
                .contains("ORDER BY updated_at DESC, id DESC")
                .contains("LIMIT :limitPlusOne");

        verify(query).setParameter("limitPlusOne", 3);
        verify(query).setParameter("ownerId", OWNER_ID);
        verify(query).setParameter("diagramType", "ERD");
        verify(query).setParameter("title", "%Ord%");

        assertThat(page.content()).hasSize(2);
        assertThat(page.hasNext()).isTrue();
        assertThat(page.nextCursor()).isEqualTo(new DiagramCursor(TS, id2));
    }

    @Test
    void subsequentCursorPageBindsKeysetTupleWithoutCountOrOffset() {
        UUID cursorId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        DiagramCursor cursor = new DiagramCursor(TS, cursorId);
        when(query.getResultList()).thenReturn(List.of());

        DiagramCursorPage page = adapter.findPublicDiagramsCursor(cursor, 20);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(entityManager).createNativeQuery(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertThat(sql)
                .contains("is_public = true")
                .contains("(updated_at, id) < (CAST(:cursorUpdatedAt AS timestamptz), CAST(:cursorId AS uuid))")
                .doesNotContainIgnoringCase("count(")
                .doesNotContainIgnoringCase("offset");

        verify(query).setParameter("cursorId", cursorId);
        verify(query).setParameter("cursorUpdatedAt", OffsetDateTime.ofInstant(TS, ZoneOffset.UTC));
        verify(query).setParameter("limitPlusOne", 21);

        assertThat(page.content()).isEmpty();
        assertThat(page.hasNext()).isFalse();
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    void subsequentCursorPageWithNullUpdatedAtHandlesNullsFirstOrder() {
        UUID cursorId = UUID.fromString("00000000-0000-0000-0000-000000000010");
        DiagramCursor cursor = new DiagramCursor(null, cursorId);
        when(query.getResultList()).thenReturn(List.of());

        adapter.findPublicDiagramsCursor(cursor, 10);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(entityManager).createNativeQuery(sqlCaptor.capture());
        assertThat(sqlCaptor.getValue())
                .contains("((updated_at IS NULL AND id < CAST(:cursorId AS uuid)) OR updated_at IS NOT NULL)");
        verify(query).setParameter("cursorId", cursorId);
        verify(query).setParameter("limitPlusOne", 11);
    }

    private static Object[] row(UUID id, String title, Instant updatedAt) {
        return new Object[]{id, title, "UML", 1, false, OWNER_ID, OWNER_ID, updatedAt, updatedAt};
    }
}
