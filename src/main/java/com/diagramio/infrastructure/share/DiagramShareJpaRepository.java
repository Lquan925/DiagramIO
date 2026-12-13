package com.diagramio.infrastructure.share;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface DiagramShareJpaRepository extends JpaRepository<DiagramShareEntity, UUID> {

    Page<DiagramShareEntity> findByDiagramId(UUID diagramId, Pageable pageable);

    @Query("select s from DiagramShareEntity s where s.diagramId = :diagramId "
            + "and (s.expiresAt is null or s.expiresAt > :now)")
    Page<DiagramShareEntity> findActiveByDiagramId(@Param("diagramId") UUID diagramId,
                                                   @Param("now") Instant now,
                                                   Pageable pageable);

    @Query("select s from DiagramShareEntity s where s.diagramId = :diagramId "
            + "and s.expiresAt is not null and s.expiresAt <= :now")
    Page<DiagramShareEntity> findExpiredByDiagramId(@Param("diagramId") UUID diagramId,
                                                    @Param("now") Instant now,
                                                    Pageable pageable);

    Optional<DiagramShareEntity> findByShareToken(String shareToken);

    boolean existsByShareToken(String shareToken);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("update DiagramShareEntity s set s.role = :role where s.id = :id and s.diagramId = :diagramId")
    int updateRole(@Param("id") UUID id, @Param("diagramId") UUID diagramId, @Param("role") String role);
}
