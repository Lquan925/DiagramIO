package com.diagramio.domain.export;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.access.DiagramAccess;
import com.diagramio.domain.access.Permission;
import com.diagramio.domain.exception.ServiceUnavailableException;
import com.diagramio.domain.exception.UnauthorizedException;
import java.time.Clock;
import java.util.UUID;

public final class ExportSubmissionService {
    private final DiagramAccess access;
    private final ExportSubmissionStore store;
    private final Clock clock;
    private final int maxAttempts;
    private final boolean enabled;
    private final TransactionRunner transactions;
    public ExportSubmissionService(DiagramAccess access, ExportSubmissionStore store,
                                   Clock clock, int maxAttempts, boolean enabled, TransactionRunner transactions) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be positive");
        this.access=access; this.store=store; this.clock=clock; this.maxAttempts=maxAttempts; this.enabled=enabled;this.transactions=transactions;
    }
    public ExportJob submit(UUID id, Caller caller, ExportFormat format) {
        if (caller.userId()==null) throw new UnauthorizedException("Account required to create exports");
        if (!enabled) throw new ServiceUnavailableException("Async export is disabled");
        return transactions.inTransaction(() -> {
        var diagram=access.require(id, caller, Permission.VIEW);
        var now=clock.instant();
        var snapshot=new ExportSnapshot(ExportSnapshot.referenceFor(id,diagram.getVersion()), id, diagram.getVersion(),
                diagram.getTitle(), diagram.getData(), now);
        var job=ExportJob.pending(UUID.randomUUID(), id, caller.userId(), format, snapshot.snapshotId(), now);
        store.submit(job, snapshot, maxAttempts);
        return job;
        });
    }
}
