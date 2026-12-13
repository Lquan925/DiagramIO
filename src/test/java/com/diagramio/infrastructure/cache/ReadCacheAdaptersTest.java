package com.diagramio.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import com.diagramio.domain.share.DiagramShare;
import com.diagramio.domain.share.SharePage;
import com.diagramio.domain.share.ShareStatusFilter;
import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionRepository;
import com.diagramio.domain.version.DiagramVersionService;
import com.diagramio.domain.version.RestoreResult;
import com.diagramio.infrastructure.diagram.DiagramEntity;
import com.diagramio.infrastructure.diagram.DiagramJpaRepository;
import com.diagramio.infrastructure.diagram.DiagramMapper;
import com.diagramio.infrastructure.diagram.DiagramRepositoryAdapter;
import com.diagramio.infrastructure.share.DiagramShareEntity;
import com.diagramio.infrastructure.share.DiagramShareJpaRepository;
import com.diagramio.infrastructure.share.DiagramShareMapper;
import com.diagramio.infrastructure.share.DiagramShareRepositoryAdapter;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ReadCacheAdaptersTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final UUID DIAGRAM_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OWNER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID SHARE_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String TOKEN = "share-token";
    private static final DiagramData UPDATED_DATA = DiagramData.of("{\"nodes\":[{\"id\":\"new\"}],\"edges\":[]}");

    private final ReadCache cache = new ReadCache(new ReadCacheProperties(ReadCacheProperties.Mode.LOCAL,
            16_384, Duration.ofMinutes(1), 10, Duration.ofMinutes(1)), Clock.fixed(NOW, ZoneOffset.UTC), () -> 0L);
    private final DiagramJpaRepository diagramJpa = mock(DiagramJpaRepository.class);
    private final DiagramShareJpaRepository shareJpa = mock(DiagramShareJpaRepository.class);
    private final DiagramMapper diagramMapper = new DiagramMapper();
    private final DiagramShareMapper shareMapper = new DiagramShareMapper();
    private final DiagramRepositoryAdapter diagrams = new DiagramRepositoryAdapter(
            diagramJpa, diagramMapper, mock(EntityManager.class), cache);
    private final DiagramShareRepositoryAdapter shares = new DiagramShareRepositoryAdapter(shareJpa, shareMapper, cache);

    @Test
    void repeatedAdapterReadsHitCacheAndDoNotExposeMappedEntityOrDiagramMutations() {
        DiagramEntity stored = diagramMapper.toEntity(diagram("Stored"));
        DiagramShare originalShare = share(ShareRole.VIEW);
        DiagramShareEntity storedShare = shareMapper.toEntity(originalShare);
        when(diagramJpa.findById(DIAGRAM_ID)).thenReturn(Optional.of(stored));
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.of(storedShare));

        Diagram first = diagrams.findById(DIAGRAM_ID).orElseThrow();
        assertThat(shares.findByShareToken(TOKEN).orElseThrow()).usingRecursiveComparison().isEqualTo(originalShare);
        first.setTitle("Caller mutation");
        first.setData(UPDATED_DATA);
        stored.setTitle("Entity mutation");
        stored.setData(UPDATED_DATA.json());
        storedShare.setRole(ShareRole.EDIT.value());
        storedShare.setExpiresAt(NOW.minusSeconds(1));

        assertThat(diagrams.findById(DIAGRAM_ID).orElseThrow()).usingRecursiveComparison().isEqualTo(diagram("Stored"));
        assertThat(shares.findByShareToken(TOKEN).orElseThrow()).usingRecursiveComparison().isEqualTo(originalShare);
        verify(diagramJpa).findById(DIAGRAM_ID);
        verify(shareJpa).findByShareToken(TOKEN);
    }

    @Test
    void diagramSaveInvalidatesOnlySavedDiagramAndReloadsPersistedContent() {
        Diagram original = diagram("Original");
        Diagram persisted = diagram("Saved");
        persisted.setData(UPDATED_DATA);
        persisted.setVersion(2);
        persisted.setPublic(true);
        UUID otherId = UUID.randomUUID();
        Diagram unrelated = diagram("Unrelated");
        unrelated.setId(otherId);
        when(diagramJpa.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagramMapper.toEntity(original)),
                Optional.of(diagramMapper.toEntity(persisted)));
        when(diagramJpa.findById(otherId)).thenReturn(Optional.of(diagramMapper.toEntity(unrelated)));
        when(diagramJpa.saveAndFlush(any(DiagramEntity.class))).thenReturn(diagramMapper.toEntity(persisted));
        warmShare();
        diagrams.findById(otherId);
        Diagram changed = diagrams.findById(DIAGRAM_ID).orElseThrow();
        changed.setTitle("Saved");
        changed.setData(UPDATED_DATA);
        changed.setPublic(true);

        assertThat(diagrams.save(changed)).usingRecursiveComparison().isEqualTo(persisted);
        assertThat(diagrams.findById(DIAGRAM_ID).orElseThrow()).usingRecursiveComparison().isEqualTo(persisted);
        assertThat(diagrams.findById(otherId).orElseThrow()).usingRecursiveComparison().isEqualTo(unrelated);
        assertThat(shares.findByShareToken(TOKEN).orElseThrow().getRole()).isEqualTo(ShareRole.EDIT);
        ArgumentCaptor<DiagramEntity> written = ArgumentCaptor.forClass(DiagramEntity.class);
        verify(diagramJpa).saveAndFlush(written.capture());
        assertThat(diagramMapper.toDomain(written.getValue())).usingRecursiveComparison().isEqualTo(changed);
        verify(diagramJpa, times(2)).findById(DIAGRAM_ID);
        verify(diagramJpa).findById(otherId);
        verify(shareJpa).findByShareToken(TOKEN);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedDiagramSaveNeitherEvictsNorLeaksMutatedContent(boolean optimisticConflict) {
        Diagram original = diagram("Committed");
        when(diagramJpa.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagramMapper.toEntity(original)));
        RuntimeException failure = optimisticConflict
                ? new OptimisticLockingFailureException("Concurrent update")
                : new DataIntegrityViolationException("Write failed");
        when(diagramJpa.saveAndFlush(any(DiagramEntity.class))).thenThrow(failure);
        Diagram changed = diagrams.findById(DIAGRAM_ID).orElseThrow();
        changed.setTitle("Must not leak");
        changed.setData(UPDATED_DATA);
        changed.setPublic(true);
        changed.setVersion(99);

        if (optimisticConflict) {
            assertThatThrownBy(() -> diagrams.save(changed)).isInstanceOf(OptimisticLockConflictException.class);
        } else {
            assertThatThrownBy(() -> diagrams.save(changed)).isSameAs(failure);
        }

        assertThat(diagrams.findById(DIAGRAM_ID).orElseThrow()).usingRecursiveComparison().isEqualTo(original);
        verify(diagramJpa).saveAndFlush(any(DiagramEntity.class));
        // Conflict translation deliberately makes one additional, uncached version lookup.
        verify(diagramJpa, times(optimisticConflict ? 2 : 1)).findById(DIAGRAM_ID);
    }

    @Test
    void shareSaveInvalidatesOnlySavedTokenAndLeavesOtherTokensWarm() {
        String otherToken = "other-share";
        DiagramShare otherShare = new DiagramShare(UUID.randomUUID(), DIAGRAM_ID, otherToken,
                ShareRole.VIEW, NOW, NOW.plusSeconds(120));
        when(shareJpa.findByShareToken(otherToken)).thenReturn(Optional.of(shareMapper.toEntity(otherShare)));
        assertThat(shares.findByShareToken(otherToken).orElseThrow())
                .usingRecursiveComparison().isEqualTo(otherShare);

        DiagramShare downgraded = share(ShareRole.VIEW);
        warmDiagram();
        warmShare();
        when(shareJpa.save(any(DiagramShareEntity.class))).thenReturn(shareMapper.toEntity(downgraded));
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.of(shareMapper.toEntity(downgraded)));

        assertThat(shares.save(downgraded)).usingRecursiveComparison().isEqualTo(downgraded);
        assertThat(shares.findByShareToken(TOKEN).orElseThrow()).usingRecursiveComparison().isEqualTo(downgraded);
        assertThat(shares.findByShareToken(otherToken).orElseThrow())
                .usingRecursiveComparison().isEqualTo(otherShare);
        assertThat(diagrams.findById(DIAGRAM_ID)).isPresent();
        ArgumentCaptor<DiagramShareEntity> written = ArgumentCaptor.forClass(DiagramShareEntity.class);
        verify(shareJpa).save(written.capture());
        assertThat(shareMapper.toDomain(written.getValue())).usingRecursiveComparison().isEqualTo(downgraded);
        verify(shareJpa, times(2)).findByShareToken(TOKEN);
        verify(shareJpa, times(1)).findByShareToken(otherToken);
        verify(diagramJpa).findById(DIAGRAM_ID);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restoreBypassesWarmDiagramCacheAndInvalidatesOnlyAfterCommit(boolean commit) {
        Diagram cachedBefore = diagram("Current");
        cachedBefore.setData(UPDATED_DATA);
        cachedBefore.setVersion(2);
        Diagram dbInsideTx = diagram("LatestInDb");
        dbInsideTx.setData(UPDATED_DATA);
        dbInsideTx.setVersion(2);
        Diagram persistedAfterRestore = diagram("LatestInDb");
        persistedAfterRestore.setData(DiagramData.EMPTY);
        persistedAfterRestore.setVersion(3);

        when(diagramJpa.findById(DIAGRAM_ID)).thenReturn(
                Optional.of(diagramMapper.toEntity(cachedBefore)),
                Optional.of(diagramMapper.toEntity(dbInsideTx)),
                Optional.of(diagramMapper.toEntity(persistedAfterRestore)));
        when(diagramJpa.saveAndFlush(any(DiagramEntity.class)))
                .thenReturn(diagramMapper.toEntity(persistedAfterRestore));

        // Warm cache before restore.
        assertThat(diagrams.findById(DIAGRAM_ID).orElseThrow().getTitle()).isEqualTo("Current");

        UUID versionId = UUID.randomUUID();
        DiagramVersionRepository versionRepo = mock(DiagramVersionRepository.class);
        when(versionRepo.findByIdAndDiagramId(versionId, DIAGRAM_ID))
                .thenReturn(Optional.of(new DiagramVersion(versionId, DIAGRAM_ID, 1, DiagramData.EMPTY,
                        "Initial", OWNER_ID, NOW.minusSeconds(30))));
        when(versionRepo.maxVersionNumber(DIAGRAM_ID)).thenReturn(1);
        when(versionRepo.save(any(DiagramVersion.class))).thenAnswer(inv -> inv.getArgument(0));

        AtomicBoolean cacheRemainedWarmBeforeCommit = new AtomicBoolean(false);
        TransactionRunner txRunner = new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                TransactionSynchronizationManager.initSynchronization();
                TransactionSynchronizationManager.setActualTransactionActive(true);
                try {
                    T result = work.get();
                    TransactionSynchronizationManager.setActualTransactionActive(false);
                    cacheRemainedWarmBeforeCommit.set(
                            "Current".equals(diagrams.findById(DIAGRAM_ID).orElseThrow().getTitle()));
                    TransactionSynchronizationManager.setActualTransactionActive(true);
                    List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
                    if (commit) {
                        syncs.forEach(TransactionSynchronization::afterCommit);
                    }
                    syncs.forEach(s -> s.afterCompletion(commit
                            ? TransactionSynchronization.STATUS_COMMITTED
                            : TransactionSynchronization.STATUS_ROLLED_BACK));
                    return result;
                } finally {
                    TransactionSynchronizationManager.clear();
                }
            }
        };

        DiagramVersionService versionService = new DiagramVersionService(
                diagrams, versionRepo, txRunner, Clock.fixed(NOW, ZoneOffset.UTC));
        RestoreResult result = versionService.restore(DIAGRAM_ID, versionId, dbInsideTx.getVersion(), Caller.user(OWNER_ID));

        assertThat(result.diagram().getData()).isEqualTo(DiagramData.EMPTY);
        assertThat(cacheRemainedWarmBeforeCommit).isTrue();
        if (commit) {
            Diagram reloaded = diagrams.findById(DIAGRAM_ID).orElseThrow();
            assertThat(reloaded.getData()).isEqualTo(DiagramData.EMPTY);
            assertThat(reloaded.getVersion()).isEqualTo(3);
            verify(diagramJpa, times(3)).findById(DIAGRAM_ID);
        } else {
            Diagram stillCached = diagrams.findById(DIAGRAM_ID).orElseThrow();
            assertThat(stillCached.getTitle()).isEqualTo("Current");
            assertThat(stillCached.getData()).isEqualTo(UPDATED_DATA);
            verify(diagramJpa, times(2)).findById(DIAGRAM_ID);
        }
    }

    @Test
    void successfulRoleDowngradeInvalidatesOnlyMatchingShareAndLeavesOtherTokensWarm() {
        String otherToken = "other-share";
        DiagramShare otherShare = new DiagramShare(UUID.randomUUID(), DIAGRAM_ID, otherToken,
                ShareRole.VIEW, NOW, NOW.plusSeconds(120));
        when(shareJpa.findByShareToken(otherToken)).thenReturn(Optional.of(shareMapper.toEntity(otherShare)));
        shares.findByShareToken(otherToken);

        warmShare();
        when(shareJpa.updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW.value())).thenReturn(1);
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.of(shareMapper.toEntity(share(ShareRole.VIEW))));

        assertThat(shares.updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW)).isTrue();
        assertThat(shares.findByShareToken(TOKEN).orElseThrow().getRole()).isEqualTo(ShareRole.VIEW);
        assertThat(shares.findByShareToken(otherToken).orElseThrow())
                .usingRecursiveComparison().isEqualTo(otherShare);
        verify(shareJpa).updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW.value());
        verify(shareJpa, times(2)).findByShareToken(TOKEN);
        verify(shareJpa, times(1)).findByShareToken(otherToken);
    }

    @Test
    void roleUpdateAffectingNoRowsDoesNotInvalidateExistingPermission() {
        warmShare();
        when(shareJpa.updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW.value())).thenReturn(0);

        assertThat(shares.updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW)).isFalse();
        assertThat(shares.findByShareToken(TOKEN).orElseThrow().getRole()).isEqualTo(ShareRole.EDIT);
        verify(shareJpa).updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW.value());
        verify(shareJpa).findByShareToken(TOKEN);
    }

    @Test
    void shareDeletionRevokesOnlyMatchingShareAndLeavesOtherTokensWarm() {
        String otherToken = "other-share";
        DiagramShare otherShare = new DiagramShare(UUID.randomUUID(), DIAGRAM_ID, otherToken,
                ShareRole.VIEW, NOW, NOW.plusSeconds(120));
        when(shareJpa.findByShareToken(otherToken)).thenReturn(Optional.of(shareMapper.toEntity(otherShare)));
        shares.findByShareToken(otherToken);

        warmShare();
        warmDiagram();
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.empty());

        shares.deleteById(SHARE_ID);

        assertThat(shares.findByShareToken(TOKEN)).isEmpty();
        assertThat(shares.findByShareToken(otherToken).orElseThrow())
                .usingRecursiveComparison().isEqualTo(otherShare);
        assertThat(diagrams.findById(DIAGRAM_ID)).isPresent();
        verify(shareJpa).deleteById(SHARE_ID);
        verify(shareJpa, times(2)).findByShareToken(TOKEN);
        verify(shareJpa, times(1)).findByShareToken(otherToken);
        verify(diagramJpa).findById(DIAGRAM_ID);
    }

    @ParameterizedTest
    @EnumSource(ShareWrite.class)
    void failedShareWritesDoNotEvictCommittedPermission(ShareWrite write) {
        warmShare();
        DataIntegrityViolationException failure = new DataIntegrityViolationException("Write failed");
        switch (write) {
            case SAVE -> when(shareJpa.save(any(DiagramShareEntity.class))).thenThrow(failure);
            case UPDATE -> when(shareJpa.updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW.value())).thenThrow(failure);
            case DELETE -> doThrow(failure).when(shareJpa).deleteById(SHARE_ID);
        }

        assertThatThrownBy(() -> {
            switch (write) {
                case SAVE -> shares.save(share(ShareRole.VIEW));
                case UPDATE -> shares.updateRole(SHARE_ID, DIAGRAM_ID, ShareRole.VIEW);
                case DELETE -> shares.deleteById(SHARE_ID);
            }
        }).isSameAs(failure);

        assertThat(shares.findByShareToken(TOKEN).orElseThrow().getRole()).isEqualTo(ShareRole.EDIT);
        verify(shareJpa).findByShareToken(TOKEN);
    }

    @Test
    void diagramDeletionInvalidatesOnlyDeletedDiagramAndItsShareTokens() {
        warmDiagram();
        warmShare();
        String secondToken = "second-share";
        DiagramShare secondShare = new DiagramShare(UUID.randomUUID(), DIAGRAM_ID, secondToken,
                ShareRole.VIEW, NOW, null);
        UUID otherDiagramId = UUID.randomUUID();
        String otherDiagramToken = "other-diagram-share";
        DiagramShare otherDiagramShare = new DiagramShare(UUID.randomUUID(), otherDiagramId, otherDiagramToken,
                ShareRole.EDIT, NOW, null);
        when(shareJpa.findByShareToken(secondToken)).thenReturn(Optional.of(shareMapper.toEntity(secondShare)));
        when(shareJpa.findByShareToken(otherDiagramToken)).thenReturn(Optional.of(shareMapper.toEntity(otherDiagramShare)));
        shares.findByShareToken(secondToken);
        shares.findByShareToken(otherDiagramToken);
        when(diagramJpa.findById(DIAGRAM_ID)).thenReturn(Optional.empty());
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.empty());
        when(shareJpa.findByShareToken(secondToken)).thenReturn(Optional.empty());

        diagrams.deleteById(DIAGRAM_ID);

        assertThat(diagrams.findById(DIAGRAM_ID)).isEmpty();
        assertThat(shares.findByShareToken(TOKEN)).isEmpty();
        assertThat(shares.findByShareToken(secondToken)).isEmpty();
        assertThat(shares.findByShareToken(otherDiagramToken).orElseThrow())
                .usingRecursiveComparison().isEqualTo(otherDiagramShare);
        verify(diagramJpa).deleteById(DIAGRAM_ID);
        verify(diagramJpa, times(2)).findById(DIAGRAM_ID);
        verify(shareJpa, times(2)).findByShareToken(TOKEN);
        verify(shareJpa, times(2)).findByShareToken(secondToken);
        verify(shareJpa, times(1)).findByShareToken(otherDiagramToken);
    }

    @Test
    void findByDiagramIdRoutesStatusFiltersAndStableSort() {
        PageRequest expectedPage = PageRequest.of(1, 1,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id")));
        DiagramShare s = share(ShareRole.VIEW);
        DiagramShareEntity entity = shareMapper.toEntity(s);

        when(shareJpa.findByDiagramId(DIAGRAM_ID, expectedPage))
                .thenReturn(new PageImpl<>(List.of(entity), expectedPage, 12));
        when(shareJpa.findActiveByDiagramId(DIAGRAM_ID, NOW, expectedPage))
                .thenReturn(new PageImpl<>(List.of(entity), expectedPage, 7));
        when(shareJpa.findExpiredByDiagramId(DIAGRAM_ID, NOW, expectedPage))
                .thenReturn(new PageImpl<>(List.of(entity), expectedPage, 5));

        SharePage all = shares.findByDiagramId(DIAGRAM_ID, ShareStatusFilter.ALL, NOW, 1, 1);
        SharePage active = shares.findByDiagramId(DIAGRAM_ID, ShareStatusFilter.ACTIVE, NOW, 1, 1);
        SharePage expired = shares.findByDiagramId(DIAGRAM_ID, ShareStatusFilter.EXPIRED, NOW, 1, 1);

        assertThat(all.totalElements()).isEqualTo(12);
        assertThat(all.content()).hasSize(1);
        assertThat(active.totalElements()).isEqualTo(7);
        assertThat(expired.totalElements()).isEqualTo(5);
        verify(shareJpa).findByDiagramId(DIAGRAM_ID, expectedPage);
        verify(shareJpa).findActiveByDiagramId(DIAGRAM_ID, NOW, expectedPage);
        verify(shareJpa).findExpiredByDiagramId(DIAGRAM_ID, NOW, expectedPage);
    }

    @Test
    void failedDiagramDeletionLeavesBothDiagramAndShareCachesUntouched() {
        warmDiagram();
        warmShare();
        DataIntegrityViolationException failure = new DataIntegrityViolationException("Delete failed");
        doThrow(failure).when(diagramJpa).deleteById(DIAGRAM_ID);

        assertThatThrownBy(() -> diagrams.deleteById(DIAGRAM_ID)).isSameAs(failure);

        assertThat(diagrams.findById(DIAGRAM_ID)).isPresent();
        assertThat(shares.findByShareToken(TOKEN)).isPresent();
        verify(diagramJpa).deleteById(DIAGRAM_ID);
        verify(diagramJpa).findById(DIAGRAM_ID);
        verify(shareJpa).findByShareToken(TOKEN);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realShareMapperAllowsLegacyButRejectsExpiredTokens(boolean legacy) {
        DiagramShare share = new DiagramShare(SHARE_ID, DIAGRAM_ID, TOKEN, ShareRole.VIEW,
                NOW.minusSeconds(60), legacy ? null : NOW);
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.of(shareMapper.toEntity(share)));

        assertThat(shares.findByShareToken(TOKEN).isPresent()).isEqualTo(legacy);
        assertThat(shares.findByShareToken(TOKEN).isPresent()).isEqualTo(legacy);
        verify(shareJpa, times(legacy ? 1 : 2)).findByShareToken(TOKEN);
    }

    private void warmDiagram() {
        when(diagramJpa.findById(DIAGRAM_ID)).thenReturn(Optional.of(diagramMapper.toEntity(diagram("Committed"))));
        diagrams.findById(DIAGRAM_ID).orElseThrow();
    }

    private void warmShare() {
        when(shareJpa.findByShareToken(TOKEN)).thenReturn(Optional.of(shareMapper.toEntity(share(ShareRole.EDIT))));
        shares.findByShareToken(TOKEN).orElseThrow();
    }

    private static Diagram diagram(String title) {
        return new Diagram(DIAGRAM_ID, title, DiagramType.UML, DiagramData.EMPTY, 1, false,
                OWNER_ID, OWNER_ID, NOW.minusSeconds(60), NOW);
    }

    private static DiagramShare share(ShareRole role) {
        return new DiagramShare(SHARE_ID, DIAGRAM_ID, TOKEN, role, NOW, NOW.plusSeconds(120));
    }

    private enum ShareWrite { SAVE, UPDATE, DELETE }
}
