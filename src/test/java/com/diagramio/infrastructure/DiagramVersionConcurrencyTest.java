package com.diagramio.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.diagramio.domain.access.Caller;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramRepository;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.version.DiagramVersion;
import com.diagramio.domain.version.DiagramVersionService;
import com.diagramio.domain.version.RestoreResult;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Nhiều luồng gọi lưu/khôi phục cùng lúc trên PostgreSQL thật: các yêu cầu phải xếp hàng
 * (khóa dòng sơ đồ) và đều thành công, số thứ tự phiên bản tăng tuyến tính 1..n.
 * Bỏ qua khi máy không có Docker.
 */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class DiagramVersionConcurrencyTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine");

    /** Người dùng mẫu được seed trong V2. */
    private static final UUID SEED_USER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Caller OWNER = Caller.user(SEED_USER);
    private static final DiagramData DATA_A = DiagramData.fromStorage("{\"nodes\": [{\"id\": \"A\"}], \"edges\": []}");
    private static final DiagramData DATA_B = DiagramData.fromStorage("{\"nodes\": [{\"id\": \"B\"}], \"edges\": []}");

    @Autowired
    private DiagramVersionService versionService;

    @Autowired
    private DiagramRepository diagramRepository;

    @Test
    void concurrentSavesQueueUpAndAllGetLinearNumbers() throws Exception {
        UUID diagramId = newDiagram(DATA_A).getId();

        List<DiagramVersion> saved = runConcurrently(20,
                i -> () -> versionService.createVersion(diagramId, "save " + i, null, OWNER));

        List<Integer> numbers = saved.stream().map(DiagramVersion::versionNumber).sorted().toList();
        assertThat(numbers).isEqualTo(IntStream.rangeClosed(1, 20).boxed().toList());
    }

    @Test
    void concurrentRestoresWithSameExpectedVersionHaveOneWinner() throws Exception {
        Diagram diagram = newDiagram(DATA_A);
        var target = versionService.createVersion(diagram.getId(), "target", null, OWNER);
        diagram.setData(DATA_B);
        int before = diagramRepository.save(diagram).getVersion();
        List<Boolean> outcomes = runConcurrently(2, i -> () -> {
            try {
                versionService.restore(diagram.getId(), target.id(), before, OWNER);
                return true;
            } catch (com.diagramio.domain.exception.OptimisticLockConflictException expected) {
                return false;
            }
        });
        assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        var history = versionService.listVersions(diagram.getId(), OWNER, 0, 100);
        assertThat(history.totalElements()).isEqualTo(2);
        assertThat(history.content().get(0).versionNumber()).isEqualTo(2);
        var backup = versionService.getVersion(diagram.getId(), history.content().get(0).id(), OWNER);
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(backup.data().json()))
                .isEqualTo(new com.fasterxml.jackson.databind.ObjectMapper().readTree(DATA_B.json()));
        var after = diagramRepository.findById(diagram.getId()).orElseThrow();
        assertThat(after.getVersion()).isEqualTo(before + 1);
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(after.getData().json()))
                .isEqualTo(new com.fasterxml.jackson.databind.ObjectMapper().readTree(DATA_A.json()));
    }

    @Test
    void sequentialRestoresUseFreshVersionsAndBackUpPreviousState() throws Exception {
        Diagram diagram = newDiagram(DATA_A);
        var target = versionService.createVersion(diagram.getId(), "target", null, OWNER);
        diagram.setData(DATA_B);
        int before = diagramRepository.save(diagram).getVersion();
        for (int i = 0; i < 3; i++) {
            int current = diagramRepository.findById(diagram.getId()).orElseThrow().getVersion();
            var result = versionService.restore(diagram.getId(), target.id(), current, OWNER);
            assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(result.backup().data().json()))
                    .isEqualTo(new com.fasterxml.jackson.databind.ObjectMapper().readTree((i == 0 ? DATA_B : DATA_A).json()));
        }
        assertThat(diagramRepository.findById(diagram.getId()).orElseThrow().getVersion()).isEqualTo(before + 3);
        assertThat(versionService.listVersions(diagram.getId(), OWNER, 0, 100).totalElements()).isEqualTo(4);
    }

    @Test
    void mixedSnapshotsAndRestoresSerializeWithoutLostBackups() throws Exception {
        Diagram diagram = newDiagram(DATA_A);
        var target = versionService.createVersion(diagram.getId(), "target", null, OWNER);
        var storedTarget = versionService.getVersion(diagram.getId(), target.id(), OWNER);
        diagram.setData(DATA_B);
        int before = diagramRepository.save(diagram).getVersion();
        List<Integer> numbers = runConcurrently(20, i -> () -> i % 2 == 0
                ? versionService.createVersion(diagram.getId(), "mixed " + i, null, OWNER).versionNumber()
                : restoreOrConflict(diagram.getId(), target.id()));
        var accepted = numbers.stream().filter(n -> n > 0).sorted().toList();
        assertThat(accepted).containsExactlyElementsOf(IntStream.rangeClosed(2, accepted.size() + 1).boxed().toList());
        var history = versionService.listVersions(diagram.getId(), OWNER, 0, 100);
        assertThat(history.totalElements()).isEqualTo(accepted.size() + 1);
        Diagram after = diagramRepository.findById(diagram.getId()).orElseThrow();
        assertThat(after.getVersion()).isEqualTo(before + accepted.size() - 10);
        assertThat(after.getData().json()).contains("\"A\"");
        assertThat(versionService.getVersion(diagram.getId(), target.id(), OWNER)).isEqualTo(storedTarget);
    }

    private int restoreOrConflict(UUID diagramId, UUID targetId) {
        int expected = diagramRepository.findById(diagramId).orElseThrow().getVersion();
        try {
            return versionService.restore(diagramId, targetId, expected, OWNER).backup().versionNumber();
        } catch (com.diagramio.domain.exception.OptimisticLockConflictException conflict) {
            return 0;
        }
    }

    private Diagram newDiagram(DiagramData data) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return diagramRepository.save(new Diagram(null, "race", DiagramType.ERD, data, 1, false, SEED_USER, SEED_USER, now, now));
    }

    /** Chạy n tác vụ cùng một thời điểm và trả về kết quả; ném lỗi nếu có tác vụ thất bại. */
    private static <T> List<T> runConcurrently(int n, java.util.function.IntFunction<Callable<T>> task)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Callable<T> work = task.apply(i);
                futures.add(pool.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start gate timed out");
                    return work.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
