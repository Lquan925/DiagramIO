package com.diagramio.domain.export;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.diagramio.domain.access.*;
import com.diagramio.domain.diagram.*;
import com.diagramio.domain.exception.*;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
class ExportSubmissionServiceTest {
    private final com.diagramio.domain.TransactionRunner transactions=new com.diagramio.domain.TransactionRunner() {
        public <T> T inTransaction(java.util.function.Supplier<T> work){return work.get();}
    };
    @Test void accountAndViewPermissionRequiredBeforeDurableSubmission() {
        var access=mock(DiagramAccess.class);var store=mock(ExportSubmissionStore.class);var id=UUID.randomUUID();
        var user=Caller.user(UUID.randomUUID());var diagram=new Diagram();diagram.setId(id);diagram.setTitle("Test");diagram.setVersion(1);diagram.setData(DiagramData.EMPTY);
        when(access.require(id,user,Permission.VIEW)).thenReturn(diagram);
        var service=new ExportSubmissionService(access,store,Clock.systemUTC(),3,true,transactions);
        assertThatThrownBy(()->service.submit(id,Caller.anonymous(),ExportFormat.JSON)).isInstanceOf(UnauthorizedException.class);
        var j=service.submit(id,user,ExportFormat.JSON);assertThat(j.status()).isEqualTo(ExportJobStatus.PENDING);
        verify(access).require(id,user,Permission.VIEW);verify(store).submit(eq(j),any(ExportSnapshot.class),eq(3));
    }
    @Test void deniedPermissionDoesNotCreateJob() {
        var access=mock(DiagramAccess.class);var store=mock(ExportSubmissionStore.class);var id=UUID.randomUUID();var user=Caller.user(UUID.randomUUID());
        when(access.require(id,user,Permission.VIEW)).thenThrow(new ForbiddenException("Denied"));
        var service=new ExportSubmissionService(access,store,Clock.systemUTC(),3,true,transactions);
        assertThatThrownBy(()->service.submit(id,user,ExportFormat.JSON)).isInstanceOf(ForbiddenException.class);verifyNoInteractions(store);
    }
}
