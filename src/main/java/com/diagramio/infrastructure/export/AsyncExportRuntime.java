package com.diagramio.infrastructure.export;

import com.diagramio.config.AsyncExportProperties;
import com.diagramio.domain.export.*;
import com.diagramio.domain.exception.StorageUnavailableException;
import io.micrometer.core.instrument.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Bounded executor. No DB transaction is held while rendering, Redis or object storage is called. */
public class AsyncExportRuntime implements AutoCloseable {
    private static final Logger log=LoggerFactory.getLogger(AsyncExportRuntime.class);
    private final JdbcExportJobRepository jobs;
    private final ExportStreamClient queue;
    private final ExportRenderer renderer;
    private final ExportStorage storage;
    private final AsyncExportProperties policy;
    private final Semaphore slots;
    private final ExecutorService workers;
    private final ScheduledExecutorService heartbeats;
    private final MeterRegistry meters;
    private final java.util.concurrent.atomic.AtomicInteger waiting=new java.util.concurrent.atomic.AtomicInteger();
    public AsyncExportRuntime(JdbcExportJobRepository jobs,ExportStreamClient queue,ExportRenderer renderer,
                              ExportStorage storage,AsyncExportProperties policy,MeterRegistry meters) {
        this.jobs=jobs;this.queue=queue;this.renderer=renderer;this.storage=storage;this.policy=policy;this.meters=meters;
        slots=new Semaphore(policy.concurrency()); workers=Executors.newFixedThreadPool(policy.concurrency());
        heartbeats=Executors.newScheduledThreadPool(policy.concurrency());
        Gauge.builder("export.worker.active",slots,s->policy.concurrency()-s.availablePermits()).register(meters);
        Gauge.builder("export.jobs.pending",waiting,java.util.concurrent.atomic.AtomicInteger::get).register(meters);
    }
    @Scheduled(fixedDelayString="${export.async.dispatch-delay:100}")
    public void dispatch() {
        if(!policy.publisherEnabled()) return;
        try {
            for(int i=0;i<10;i++) {
                var next=jobs.nextDispatch();if(next.isEmpty())break;
                queue.publish(next.get().job());jobs.published(next.get());meters.counter("export.queue.published").increment();
            }
        } catch(RuntimeException unavailable) { meters.counter("export.queue.errors").increment(); }
    }
    @Scheduled(fixedDelayString="${export.async.recovery-delay:5000}")
    public void recover() {
        if(policy.publisherEnabled()) try { jobs.redispatchLost(); } catch(RuntimeException e) {log.warn("Export recovery DB unavailable");}
        try { waiting.set(jobs.counts().getOrDefault("PENDING",0L).intValue()); } catch(RuntimeException ignored) { }
    }
    @Scheduled(fixedDelayString="${export.async.poll-delay:100}")
    public void poll() {
        if(!policy.workerEnabled())return;
        while(slots.tryAcquire()) {
            try {
                var m=queue.read(policy.reclaimIdle());
                if(m.isEmpty()) {slots.release();break;}
                workers.submit(()->{try{process(m.get());}finally{slots.release();}});
            } catch(RuntimeException unavailable) { slots.release();meters.counter("export.queue.errors").increment();break; }
        }
    }
    private void process(ExportStreamClient.Message message) {
        try {
            var claimed=jobs.claim(message.jobId(),UUID.randomUUID(),policy.leaseDuration(),policy.maxAttempts());
            if(claimed.isEmpty()) {
                jobs.findById(message.jobId()).filter(j->j.status()==ExportJobStatus.COMPLETED || j.status()==ExportJobStatus.FAILED).ifPresent(j->queue.ack(message));return;
            }
            var job=claimed.get();
            if(job.status()!=ExportJobStatus.PROCESSING) {queue.ack(message);meters.counter("export.jobs.failed").increment();return;}
            execute(job,message);
        } catch(RuntimeException unavailable) {meters.counter("export.worker.errors").increment();}
    }
    private void execute(ExportJob job,ExportStreamClient.Message message) {
        var owner=job.activeLease();var lost=new AtomicBoolean();var finished=new AtomicBoolean();Object lifecycle=new Object();Thread thread=Thread.currentThread();
        long start=System.nanoTime(),deadline=start+policy.jobTimeout().toNanos();
        var heartbeat=heartbeats.scheduleAtFixedRate(()->{
            try {
                if(System.nanoTime()>=deadline || jobs.renew(job.jobId(),owner,policy.leaseDuration()).isEmpty()) { synchronized(lifecycle) { if(!finished.get()) {lost.set(true);thread.interrupt();} } }
            } catch(RuntimeException e) { synchronized(lifecycle) { if(!finished.get()) {lost.set(true);thread.interrupt();} } }
        },policy.heartbeat().toMillis(),policy.heartbeat().toMillis(),TimeUnit.MILLISECONDS);
        try {
            var snapshot=jobs.snapshot(job.snapshotRef());
            if(snapshot.isEmpty()) {
                if(jobs.fail(job.jobId(),owner,ExportFailure.SNAPSHOT_UNAVAILABLE))queue.ack(message);return;
            }
            var content=renderer.render(snapshot.get(),job.format());
            if(lost.get() || System.nanoTime()>=deadline)return;
            var artifact=storage.store(job.jobId(),owner,content);
            if(!lost.get() && System.nanoTime()<deadline && jobs.complete(job.jobId(),owner,artifact)) {
                meters.counter("export.jobs.completed").increment();queue.ack(message);
            }
        } catch(StorageUnavailableException | io.github.resilience4j.circuitbreaker.CallNotPermittedException | io.github.resilience4j.bulkhead.BulkheadFullException transientFailure) {
            // Leave processing and message pending; reclaim after lease expiry. Inner SDK retry remains bounded.
            meters.counter("export.worker.retryable").increment();
        } catch(RuntimeException failure) {
            if(!lost.get() && jobs.fail(job.jobId(),owner,ExportFailure.RENDER_FAILED)) {
                meters.counter("export.jobs.failed").increment();queue.ack(message);
            }
        } finally {
            synchronized(lifecycle) {finished.set(true);heartbeat.cancel(false);Thread.interrupted();}
            meters.timer("export.job.processing").record(System.nanoTime()-start,TimeUnit.NANOSECONDS);
        }
    }
    @Override public void close() {workers.shutdownNow();heartbeats.shutdownNow();}
}
