package com.diagramio.api;

import com.diagramio.domain.DatabaseHealth;
import com.diagramio.domain.DependencyHealthCheck;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Trạng thái dịch vụ và các phụ thuộc hạ tầng: 200 nếu các phụ thuộc chính đều ổn, 503 nếu lỗi.
 * Cache kết quả (mặc định 2s) và giới hạn timeout từng kiểm tra (mặc định 1s) để tránh spam SELECT 1 hay treo thread.
 */
@RestController
@RequestMapping("/api/v1/health")
@Tag(name = "System", description = "Trạng thái dịch vụ")
@SecurityRequirements
public class HealthController {

    private final DatabaseHealth databaseHealth;
    private final List<DependencyHealthCheck> dependencyChecks;
    private final Clock clock;
    private final Duration cacheTtl;
    private final Duration checkTimeout;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private volatile CachedSnapshot cached;

    @Autowired
    public HealthController(DatabaseHealth databaseHealth,
                            ObjectProvider<List<DependencyHealthCheck>> dependencyChecksProvider,
                            ObjectProvider<Clock> clockProvider,
                            @Value("${health.cache-ttl:2s}") Duration cacheTtl,
                            @Value("${health.check-timeout:1s}") Duration checkTimeout) {
        this(databaseHealth,
                dependencyChecksProvider.getIfAvailable(List::of),
                clockProvider.getIfAvailable(Clock::systemUTC),
                cacheTtl,
                checkTimeout);
    }

    HealthController(DatabaseHealth databaseHealth,
                     List<DependencyHealthCheck> dependencyChecks,
                     Clock clock,
                     Duration cacheTtl,
                     Duration checkTimeout) {
        this.databaseHealth = databaseHealth;
        this.dependencyChecks = dependencyChecks == null ? List.of() : List.copyOf(dependencyChecks);
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.cacheTtl = cacheTtl == null ? Duration.ZERO : cacheTtl;
        this.checkTimeout = checkTimeout == null || checkTimeout.isZero() || checkTimeout.isNegative()
                ? Duration.ofSeconds(1)
                : checkTimeout;
    }

    @GetMapping
    @Operation(summary = "Kiểm tra dịch vụ và kết nối phụ thuộc (CSDL, Replica, Redis, MinIO)")
    @ApiResponse(responseCode = "200", description = "Dịch vụ và các phụ thuộc chính hoạt động")
    @ApiResponse(responseCode = "503", description = "Mất kết nối phụ thuộc chính")
    public ResponseEntity<Map<String, String>> health() {
        CachedSnapshot snapshot = currentSnapshot();
        return ResponseEntity.status(snapshot.overallUp() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(snapshot.body());
    }

    private CachedSnapshot currentSnapshot() {
        Instant now = clock.instant();
        CachedSnapshot current = cached;
        if (current != null && !cacheTtl.isZero() && !cacheTtl.isNegative() && now.isBefore(current.expiresAt())) {
            return current;
        }
        synchronized (this) {
            now = clock.instant();
            current = cached;
            if (current != null && !cacheTtl.isZero() && !cacheTtl.isNegative() && now.isBefore(current.expiresAt())) {
                return current;
            }
            CachedSnapshot fresh = probeAll(now);
            cached = fresh;
            return fresh;
        }
    }

    private CachedSnapshot probeAll(Instant now) {
        boolean databaseUp = runWithTimeout(databaseHealth::isUp);
        boolean overallUp = databaseUp;

        Map<String, String> details = new LinkedHashMap<>();
        details.put("status", "UP"); // placeholder, updated after all checks
        details.put("database", databaseUp ? "UP" : "DOWN");

        for (DependencyHealthCheck check : dependencyChecks) {
            boolean up = runWithTimeout(check::isUp);
            details.put(check.name(), up ? "UP" : "DOWN");
            if (check.critical() && !up) {
                overallUp = false;
            }
        }
        details.put("status", overallUp ? "UP" : "DOWN");
        return new CachedSnapshot(overallUp, Map.copyOf(details), now.plus(cacheTtl));
    }

    private boolean runWithTimeout(BooleanSupplier check) {
        CompletableFuture<Boolean> future = CompletableFuture.supplyAsync(() -> {
            try {
                return check.getAsBoolean();
            } catch (RuntimeException ex) {
                return false;
            }
        }, executor);
        try {
            return Boolean.TRUE.equals(future.get(checkTimeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (Exception ex) {
            future.cancel(true);
            return false;
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private record CachedSnapshot(boolean overallUp, Map<String, String> body, Instant expiresAt) {
    }
}
