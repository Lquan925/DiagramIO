package com.diagramio.infrastructure.export;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.diagramio.config.AsyncExportProperties;
import com.diagramio.domain.export.*;
import com.diagramio.domain.diagram.DiagramData;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.RecordId;

class AsyncExportConcurrencyTest {
    @Test void twoBlockedTasksPreventPrefetchAndThirdExecution() throws Exception {
        var jobs=mock(JdbcExportJobRepository.class);var queue=mock(ExportStreamClient.class);
        var policy=new AsyncExportProperties(true,false,true,"localhost",6379,"unused",2,3,
                Duration.ofSeconds(90),Duration.ofSeconds(30),Duration.ofSeconds(100),Duration.ofSeconds(120));
        AtomicInteger reads=new AtomicInteger();CountDownLatch started=new CountDownLatch(2),release=new CountDownLatch(1);
        when(queue.read(any())).thenAnswer(a->Optional.of(new ExportStreamClient.Message(RecordId.of(reads.incrementAndGet()+"-0"),UUID.randomUUID())));
        when(jobs.claim(any(),any(),any(),anyInt())).thenAnswer(a->{
            var now=Instant.now();return Optional.of(ExportJob.pending(a.getArgument(0),UUID.randomUUID(),null,ExportFormat.JSON,UUID.randomUUID(),now).claim(a.getArgument(1),now,policy.leaseDuration(),3));
        });
        when(jobs.snapshot(any())).thenAnswer(a->Optional.of(new ExportSnapshot(a.getArgument(0),UUID.randomUUID(),0,"Test",DiagramData.EMPTY,Instant.now())));
        when(jobs.complete(any(),any(),any())).thenReturn(true);
        ExportRenderer renderer=(snapshot,format)->{
            started.countDown();try {if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test timeout");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
            return new ExportContent(new byte[]{1},"application/json");
        };
        ExportStorage storage=(id,lease,content)->new ExportArtifact("exports/"+id+"/1/result.json","application/json",1);
        var metrics=new SimpleMeterRegistry();
        try(var runtime=new AsyncExportRuntime(jobs,queue,renderer,storage,policy,metrics)) {
            runtime.poll();assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();runtime.poll();
            assertThat(reads.get()).isEqualTo(2);assertThat(metrics.get("export.worker.active").gauge().value()).isEqualTo(2);
            release.countDown();verify(queue,timeout(5000).times(2)).ack(any());
        } finally {release.countDown();metrics.close();}
    }
}
