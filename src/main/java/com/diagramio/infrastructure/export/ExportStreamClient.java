package com.diagramio.infrastructure.export;

import com.diagramio.domain.export.ExportJob;
import com.diagramio.config.AsyncExportProperties;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.*;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Dedicated queue connection; never reuses Redis cache or exposes its password in logs. */
public class ExportStreamClient implements AutoCloseable {
    public static final String STREAM="diagramio:queue:exports:v1", GROUP="export-workers-v1";
    private final LettuceConnectionFactory factory;
    private final StringRedisTemplate template;
    private final String consumer="export-"+UUID.randomUUID();
    private volatile boolean ready;
    public ExportStreamClient(AsyncExportProperties p) {
        try {
            String secret=Files.readString(Path.of(p.passwordFile())).trim();
            if (!secret.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("Invalid queue secret format");
            var config=new RedisStandaloneConfiguration(p.queueHost(),p.queuePort());config.setPassword(RedisPassword.of(secret));
            factory=new LettuceConnectionFactory(config,LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).shutdownTimeout(Duration.ofMillis(100)).build());
            factory.afterPropertiesSet();factory.start();template=new StringRedisTemplate(factory);
        } catch(java.io.IOException e) { throw new IllegalArgumentException("Cannot read queue password file"); }
    }
    private static boolean contains(Throwable error,String text) {
        for(Throwable t=error;t!=null;t=t.getCause())if(String.valueOf(t.getMessage()).contains(text))return true;
        return false;
    }
    private void ensureGroup() {
        if(ready) return;
        try { template.opsForStream().createGroup(STREAM,ReadOffset.from("0"),GROUP); }
        catch (RuntimeException e) {
            if(!contains(e,"BUSYGROUP")) {
                var seed=template.opsForStream().add(STREAM,Map.of("bootstrap","1"));
                try { template.opsForStream().createGroup(STREAM,ReadOffset.from("0"),GROUP); }
                catch(RuntimeException other) { if(!contains(other,"BUSYGROUP")) throw other; }
                if(seed!=null)template.opsForStream().delete(STREAM,seed);
            }
        }
        ready=true;
    }
    @CircuitBreaker(name="redisQueue")
    public void publish(ExportJob j) {
        template.opsForStream().add(STREAM,Map.of("schemaVersion","1","jobId",j.jobId().toString(),"diagramId",j.diagramId().toString(),"snapshotRef",j.snapshotRef().toString()));
    }
    public record Message(RecordId id,UUID jobId) {}
    @CircuitBreaker(name="redisQueue")
    public Optional<Message> read(Duration idle) {
        ensureGroup();
        try {
            List<MapRecord<String,Object,Object>> records=new ArrayList<>();
            var pending=template.opsForStream().pending(STREAM,GROUP,Range.unbounded(),10);
            if(pending!=null) for(var p:pending) {
                if(p.getElapsedTimeSinceLastDelivery().compareTo(idle)>=0) {
                    records=template.opsForStream().claim(STREAM,GROUP,consumer,idle,p.getId());break;
                }
            }
            if(records==null || records.isEmpty()) records=template.opsForStream().read(Consumer.from(GROUP,consumer),StreamReadOptions.empty().count(1),StreamOffset.create(STREAM,ReadOffset.lastConsumed()));
            if(records==null || records.isEmpty()) return Optional.empty();
            var record=records.getFirst();
            try {
                if(!"1".equals(record.getValue().get("schemaVersion"))) throw new IllegalArgumentException();
                return Optional.of(new Message(record.getId(),UUID.fromString(String.valueOf(record.getValue().get("jobId")))));
            } catch(IllegalArgumentException invalid) {
                template.opsForStream().add(STREAM+":dead",Map.of("messageId",record.getId().getValue(),"reason","INVALID_MESSAGE"));
                ack(new Message(record.getId(),null));return Optional.empty();
            }
        } catch(RuntimeException e) { ready=false;throw e; }
    }
    @CircuitBreaker(name="redisQueue")
    public void ack(Message m) {
        template.opsForStream().acknowledge(STREAM,GROUP,m.id());template.opsForStream().delete(STREAM,m.id());
    }
    public boolean healthy() { try { return "PONG".equals(template.execute((org.springframework.data.redis.core.RedisCallback<String>) c->c.ping())); } catch(RuntimeException e) {return false;} }
    @Override public void close() { factory.destroy(); }
}
