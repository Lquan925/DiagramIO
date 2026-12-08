package com.diagramio.infrastructure.diagram;

import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCursor;
import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramPage;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramSummary;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import com.diagramio.infrastructure.cache.ReadCache;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.retry.annotation.Retry;
import jakarta.persistence.EntityManager;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Repository;

@Repository
public class DiagramRepositoryAdapter implements DiagramRepository {

    private final DiagramJpaRepository repository;
    private final DiagramMapper mapper;
    private final EntityManager entityManager;
    private final ReadCache cache;

    public DiagramRepositoryAdapter(DiagramJpaRepository repository, DiagramMapper mapper,
                                    EntityManager entityManager, ReadCache cache) {
        this.repository = repository;
        this.mapper = mapper;
        this.entityManager = entityManager;
        this.cache = cache;
    }

    /**
     * Ghi ngay (saveAndFlush) để @Version kiểm tra và tăng version trong cùng lời gọi:
     * nếu người khác vừa ghi trước thì trả về 409 thay vì lỗi lúc commit.
     */
    @Override
    @Bulkhead(name = "diagramWrite", type = Bulkhead.Type.SEMAPHORE)
    public Diagram save(Diagram diagram) {
        try {
            Diagram saved = mapper.toDomain(repository.saveAndFlush(mapper.toEntity(diagram)));
            cache.diagramChanged(saved.getId());
            return saved;
        } catch (OptimisticLockingFailureException ex) {
            Integer currentVersion = repository.findById(diagram.getId()).map(DiagramEntity::getVersion).orElse(null);
            throw new OptimisticLockConflictException(diagram.getId(), diagram.getVersion(), currentVersion);
        }
    }

    @Override
    @Retry(name = "idempotentRead")
    public Optional<Diagram> findById(UUID id) {
        return cache.findDiagram(id, () -> repository.findById(id).map(mapper::toDomain));
    }

    @Override
    @Retry(name = "idempotentRead")
    public DiagramPage findByOwnerId(UUID ownerId, DiagramType diagramType, String title, int page, int size) {
        var parameters = new LinkedHashMap<String, Object>();
        String filter = buildOwnerFilter(ownerId, diagramType, title, parameters);
        return findPage(filter, parameters, page, size);
    }

    @Override
    @Retry(name = "idempotentRead")
    public DiagramPage findPublicDiagrams(int page, int size) {
        return findPage("is_public = true", Map.of(), page, size);
    }

    @Override
    @Retry(name = "idempotentRead")
    public DiagramCursorPage findByOwnerIdCursor(UUID ownerId, DiagramType diagramType, String title,
                                                 DiagramCursor cursor, int size) {
        var parameters = new LinkedHashMap<String, Object>();
        String filter = buildOwnerFilter(ownerId, diagramType, title, parameters);
        return findCursorPage(filter, parameters, cursor, size);
    }

    @Override
    @Retry(name = "idempotentRead")
    public DiagramCursorPage findPublicDiagramsCursor(DiagramCursor cursor, int size) {
        return findCursorPage("is_public = true", Map.of(), cursor, size);
    }

    @Override
    public void deleteById(UUID id) {
        repository.deleteById(id);
        cache.diagramDeleted(id);
    }

    private String buildOwnerFilter(UUID ownerId, DiagramType diagramType, String title,
                                    Map<String, Object> parameters) {
        parameters.put("ownerId", ownerId);
        StringBuilder filter = new StringBuilder("owner_id = :ownerId");
        if (diagramType != null) {
            filter.append(" AND diagram_type = :diagramType");
            parameters.put("diagramType", diagramType.name());
        }
        if (title != null && !title.isBlank()) {
            filter.append(" AND upper(title) LIKE upper(:title) ESCAPE '!'");
            parameters.put("title", "%" + title.replace("!", "!!").replace("%", "!%")
                    .replace("_", "!_") + "%");
        }
        return filter.toString();
    }

    /** A single SQL returns summary metadata and a total, including for an empty page. */
    private DiagramPage findPage(String filter, Map<String, Object> parameters, int page, int size) {
        // Only fixed SQL fragments are interpolated; user input is bound as parameters.
        // NOT MATERIALIZED lets PostgreSQL plan the count and limited page independently.
        String sql = """
                WITH filtered AS NOT MATERIALIZED (
                    SELECT id, title, diagram_type, version, is_public, owner_id,
                           updated_by, created_at, updated_at
                    FROM {h-schema}diagrams WHERE %s
                )
                SELECT p.id, p.title, p.diagram_type, p.version, p.is_public, p.owner_id,
                       p.updated_by, p.created_at, p.updated_at, totals.total
                FROM (SELECT count(*) AS total FROM filtered) totals
                LEFT JOIN (
                    SELECT id, title, diagram_type, version, is_public, owner_id,
                           updated_by, created_at, updated_at
                    FROM filtered
                    ORDER BY updated_at DESC, id DESC
                    LIMIT :size OFFSET :offset
                ) p ON true
                ORDER BY p.updated_at DESC, p.id DESC
                """.formatted(filter);
        var query = entityManager.createNativeQuery(sql);
        parameters.forEach(query::setParameter);
        query.setParameter("size", size);
        query.setParameter("offset", (long) page * size);
        @SuppressWarnings("unchecked")
        List<Object[]> rows = query.getResultList();
        var content = new ArrayList<DiagramSummary>();
        for (Object[] row : rows) {
            // LEFT JOIN preserves the total-only row when the requested page is empty.
            if (row[0] != null) {
                content.add(toDiagramSummary(row));
            }
        }
        return new DiagramPage(content, ((Number) rows.getFirst()[9]).longValue());
    }

    /** Keyset pagination: đọc tối đa size + 1 dòng theo updated_at DESC, id DESC, bỏ qua count(*) và OFFSET. */
    private DiagramCursorPage findCursorPage(String baseFilter, Map<String, Object> baseParameters,
                                             DiagramCursor cursor, int size) {
        var parameters = new LinkedHashMap<String, Object>(baseParameters);
        StringBuilder where = new StringBuilder("(").append(baseFilter).append(")");
        if (cursor != null) {
            parameters.put("cursorId", cursor.id());
            if (cursor.updatedAt() != null) {
                where.append(" AND (updated_at, id) < (CAST(:cursorUpdatedAt AS timestamptz), CAST(:cursorId AS uuid))");
                parameters.put("cursorUpdatedAt", OffsetDateTime.ofInstant(cursor.updatedAt(), ZoneOffset.UTC));
            } else {
                // PostgreSQL sắp xếp DESC mặc định đặt NULL trước giá trị khác NULL
                where.append(" AND ((updated_at IS NULL AND id < CAST(:cursorId AS uuid)) OR updated_at IS NOT NULL)");
            }
        }
        String cursorSql = """
                SELECT id, title, diagram_type, version, is_public, owner_id,
                       updated_by, created_at, updated_at
                FROM {h-schema}diagrams
                WHERE %s
                ORDER BY updated_at DESC, id DESC
                LIMIT :limitPlusOne
                """.formatted(where);
        var query = entityManager.createNativeQuery(cursorSql);
        parameters.forEach(query::setParameter);
        query.setParameter("limitPlusOne", size + 1);
        @SuppressWarnings("unchecked")
        List<Object[]> rows = query.getResultList();
        var summaries = new ArrayList<DiagramSummary>(rows.size());
        for (Object[] row : rows) {
            summaries.add(toDiagramSummary(row));
        }
        return DiagramCursorPage.fromWindow(summaries, size);
    }

    private DiagramSummary toDiagramSummary(Object[] row) {
        return new DiagramSummary((UUID) row[0], (String) row[1],
                DiagramType.valueOf((String) row[2]),
                ((Number) row[3]).intValue(), (Boolean) row[4], (UUID) row[5], (UUID) row[6],
                toInstant(row[7]), toInstant(row[8]));
    }

    private Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof Timestamp timestamp ? timestamp.toInstant() : Instant.from((TemporalAccessor) value);
    }
}
