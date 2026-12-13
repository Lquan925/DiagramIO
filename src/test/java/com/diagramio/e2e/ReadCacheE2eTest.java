package com.diagramio.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "cache.mode=local")
@Import(ReadCacheE2eTest.ClockConfiguration.class)
class ReadCacheE2eTest extends E2eTestBase {

    @Autowired
    private AdjustableClock clock;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void resetClock() {
        clock.now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    @Test
    void warmCacheStillChecksEveryCallerAndReturnsFreshContentAfterEdit() {
        Actor owner = registerAndLogin();
        Actor other = registerAndLogin();
        String id = createDiagramId(owner);
        Actor editor = other.withShare(shareToken(owner, id, "edit"));
        Actor viewer = other.withShare(shareToken(owner, id, "view"));
        getDiagram(owner, id);
        getDiagram(owner, id);
        assertStatus(get(API + "/diagrams/" + id).as(editor).send(), 200);
        assertStatus(get(API + "/diagrams/" + id).as(viewer).send(), 200);
        assertError(get(API + "/diagrams/" + id).send(), 401);
        assertError(get(API + "/diagrams/" + id).as(other).send(), 403);
        assertStatus(get(API + "/diagrams/" + id + "/shares").as(owner).send(), 200);
        assertError(post(API + "/diagrams/" + id + "/shares").as(editor).json(obj("role", "view")).send(), 403);
        assertError(delete(API + "/diagrams/" + id).as(viewer).send(), 403);

        JsonNode current = getDiagram(owner, id);
        Res updated = updateDiagram(editor, id, "Edited", "UML", current.path("version").asInt(),
                dataWith("new"), true);
        assertStatus(updated, 200);
        assertThat(updated.json().path("isPublic").asBoolean()).isFalse();
        JsonNode fresh = getDiagram(viewer, id);
        assertThat(fresh.path("title").asText()).isEqualTo("Edited");
        assertThat(fresh.path("data")).isEqualTo(dataWith("new"));
        assertError(updateDiagram(viewer, id, "Denied", "UML", fresh.path("version").asInt(),
                dataWith("denied"), false), 403);
        assertError(updateDiagram(owner, id, "Stale", "UML", current.path("version").asInt(),
                dataWith("stale"), true), 409);
        assertThat(getDiagram(owner, id).path("data")).isEqualTo(dataWith("new"));
        assertError(get(API + "/diagrams/" + createDiagramId(owner)).as(editor).send(), 403);
    }

    @Test
    void privatizingAndDeletingEvictWarmDiagramAndCascadedTokens() {
        Actor owner = registerAndLogin();
        String id = createDiagramId(owner);
        String token = shareToken(owner, id, "view");
        setPublic(owner, id, true);
        assertStatus(get(API + "/diagrams/" + id).send(), 200);
        assertStatus(get(API + "/shares/" + token).send(), 200);
        setPublic(owner, id, false);
        assertError(get(API + "/diagrams/" + id).send(), 401);
        assertStatus(get(API + "/diagrams/" + id).share(token).send(), 200);
        assertStatus(delete(API + "/diagrams/" + id).as(owner).send(), 204);
        assertError(get(API + "/diagrams/" + id).as(owner).send(), 404);
        assertError(get(API + "/diagrams/" + id).share(token).send(), 404);
        assertError(get(API + "/shares/" + token).send(), 404);
    }

    @Test
    void roleChangesAndRevocationTakeEffectOnNextRequestWithWarmTokens() {
        Actor owner = registerAndLogin();
        String id = createDiagramId(owner);
        JsonNode share = createShare(owner, id, "edit");
        String token = share.path("shareToken").asText();
        String sharePath = API + "/diagrams/" + id + "/shares/" + share.path("id").asText();
        Actor link = Actor.shareOnly(token);
        getDiagram(link, id);
        assertStatus(get(API + "/shares/" + token).send(), 200);
        Res downgrade = patch(sharePath).as(owner).json(obj("role", "view")).send();
        assertStatus(downgrade, 200);
        assertThat(downgrade.json().path("expiresAt")).isEqualTo(share.path("expiresAt"));
        JsonNode current = getDiagram(link, id);
        assertError(updateDiagram(link, id, "Denied", "UML", current.path("version").asInt(),
                dataWith("denied"), false), 403);
        assertThat(get(API + "/shares/" + token).send().json().path("role").asText()).isEqualTo("view");
        assertStatus(patch(sharePath).as(owner).json(obj("role", "edit")).send(), 200);
        assertStatus(updateDiagram(link, id, "Allowed", "UML", current.path("version").asInt(),
                dataWith("allowed"), false), 200);
        getDiagram(link, id);
        assertStatus(delete(sharePath).as(owner).send(), 204);
        assertError(get(API + "/diagrams/" + id).share(token).send(), 401);
        assertError(get(API + "/shares/" + token).send(), 404);
        assertStatus(get(API + "/diagrams/" + id).as(owner).share(token).send(), 200);
    }

    @Test
    void expiryInvalidatesBothTokenPathsWithoutRemovingIndependentOwnerOrPublicAccess() {
        Actor owner = registerAndLogin();
        Actor other = registerAndLogin();
        String id = createDiagramId(owner);
        Instant expiry = clock.instant().plusSeconds(60);
        Res created = post(API + "/diagrams/" + id + "/shares").as(owner)
                .json(obj("role", "edit", "expiresAt", expiry.toString())).send();
        assertStatus(created, 201);
        String token = created.json().path("shareToken").asText();
        String sharePath = API + "/diagrams/" + id + "/shares/" + created.json().path("id").asText();
        assertStatus(get(API + "/diagrams/" + id).share(token).send(), 200);
        assertStatus(get(API + "/shares/" + token).send(), 200);
        clock.now = expiry;
        assertError(get(API + "/diagrams/" + id).share(token).send(), 401);
        assertError(get(API + "/diagrams/" + id).as(other).share(token).send(), 403);
        assertError(get(API + "/shares/" + token).send(), 404);
        assertStatus(get(API + "/diagrams/" + id).as(owner).share(token).send(), 200);
        Res changed = patch(sharePath).as(owner).json(obj("role", "view")).send();
        assertStatus(changed, 200);
        assertThat(Instant.parse(changed.json().path("expiresAt").asText())).isEqualTo(expiry);
        assertThat(items(get(API + "/diagrams/" + id + "/shares?status=expired").as(owner).send().json()))
                .singleElement().satisfies(s -> assertThat(s.path("shareToken").asText()).isEqualTo(token));
        assertThat(items(get(API + "/diagrams/" + id + "/shares?status=active").as(owner).send().json())).isEmpty();
        assertError(get(API + "/shares/" + token).send(), 404);
        setPublic(owner, id, true);
        assertStatus(get(API + "/diagrams/" + id).share(token).send(), 200);
        assertError(get(API + "/shares/" + token).send(), 404);
        assertStatus(delete(sharePath).as(owner).send(), 204);
    }

    @Test
    void restoreEvictsWarmDiagramCacheAcrossCallersAndFailedRestoreKeepsWarmCache() {
        Actor owner = registerAndLogin();
        Actor other = registerAndLogin();
        String id = createDiagramId(owner);
        setData(owner, id, dataWith("v1"));
        String versionId = createVersion(owner, id, "Snapshot v1").path("id").asText();
        JsonNode updated = setData(owner, id, dataWith("v2"));
        int versionBeforeRestore = updated.path("version").asInt();
        setPublic(owner, id, true);

        String editToken = shareToken(owner, id, "edit");
        String viewToken = shareToken(owner, id, "view");
        Actor editor = other.withShare(editToken);
        Actor viewer = other.withShare(viewToken);

        assertThat(getDiagram(owner, id).path("data")).isEqualTo(dataWith("v2"));
        assertThat(getDiagram(editor, id).path("data")).isEqualTo(dataWith("v2"));
        assertThat(getDiagram(viewer, id).path("data")).isEqualTo(dataWith("v2"));
        assertThat(getDiagram(Actor.anonymous(), id).path("data")).isEqualTo(dataWith("v2"));
        assertThat(get(API + "/shares/" + viewToken).send().json().path("data")).isEqualTo(dataWith("v2"));

        JsonNode beforeFailedRestore = getDiagram(owner, id);
        Res historyBefore = get(API + "/diagrams/" + id + "/versions").as(owner).send();
        assertStatus(historyBefore, 200);
        Res snapshotBefore = get(API + "/diagrams/" + id + "/versions/" + versionId).as(owner).send();
        assertStatus(snapshotBefore, 200);
        assertError(post(API + "/diagrams/" + id + "/versions/" + java.util.UUID.randomUUID() + "/restore").json(obj("expectedVersion", getDiagram(owner, id).path("version").asInt()))
                .as(owner).send(), 404);
        assertError(post(API + "/diagrams/" + id + "/versions/" + versionId + "/restore").json(obj("expectedVersion", getDiagram(owner, id).path("version").asInt()))
                .as(viewer).send(), 403);
        for (Actor caller : java.util.List.of(owner, editor, viewer, Actor.anonymous())) {
            assertThat(getDiagram(caller, id)).isEqualTo(beforeFailedRestore);
        }
        Res historyAfterFailure = get(API + "/diagrams/" + id + "/versions").as(owner).send();
        assertStatus(historyAfterFailure, 200);
        assertThat(historyAfterFailure.json()).isEqualTo(historyBefore.json());
        Res snapshotAfterFailure = get(API + "/diagrams/" + id + "/versions/" + versionId).as(owner).send();
        assertStatus(snapshotAfterFailure, 200);
        assertThat(snapshotAfterFailure.json()).isEqualTo(snapshotBefore.json());
        Res sharedAfterFailure = get(API + "/shares/" + viewToken).send();
        assertStatus(sharedAfterFailure, 200);
        assertThat(sharedAfterFailure.json().path("data")).isEqualTo(dataWith("v2"));
        assertThat(sharedAfterFailure.json().path("version")).isEqualTo(beforeFailedRestore.path("version"));

        JsonNode warmBefore = getDiagram(owner, id);
        assertError(post(API + "/diagrams/" + id + "/versions/" + versionId + "/restore")
                .as(owner).json(obj("expectedVersion", warmBefore.path("version").asInt() - 1)).send(), 409);
        assertThat(getDiagram(owner, id)).isEqualTo(warmBefore);
        assertThat(allPages(owner, API + "/diagrams/" + id + "/versions")).hasSize(1);
        Res restored = post(API + "/diagrams/" + id + "/versions/" + versionId + "/restore").json(obj("expectedVersion", getDiagram(owner, id).path("version").asInt()))
                .share(editToken).send();
        assertStatus(restored, 200);
        assertThat(restored.json().path("diagramId").asText()).isEqualTo(id);
        assertThat(restored.json().path("data")).isEqualTo(dataWith("v1"));
        assertThat(restored.json().path("backupVersion").has("data")).isFalse();
        String backupId = restored.json().path("backupVersion").path("id").asText();
        assertThat(backupId).isNotBlank().isNotEqualTo(versionId);
        Res backup = get(API + "/diagrams/" + id + "/versions/" + backupId).as(owner).send();
        assertStatus(backup, 200);
        assertThat(backup.json().path("data")).isEqualTo(dataWith("v2"));
        Res originalSnapshot = get(API + "/diagrams/" + id + "/versions/" + versionId).as(owner).send();
        assertStatus(originalSnapshot, 200);
        assertThat(originalSnapshot.json()).isEqualTo(snapshotBefore.json());
        int restoredVersion = restored.json().path("version").asInt();
        assertThat(restoredVersion).isGreaterThan(versionBeforeRestore);

        for (Actor caller : java.util.List.of(owner, editor, viewer, Actor.anonymous())) {
            JsonNode fresh = getDiagram(caller, id);
            assertThat(fresh.path("data")).isEqualTo(dataWith("v1"));
            assertThat(fresh.path("version").asInt()).isEqualTo(restoredVersion);
        }
        Res sharedView = get(API + "/shares/" + viewToken).send();
        assertStatus(sharedView, 200);
        assertThat(sharedView.json().path("data")).isEqualTo(dataWith("v1"));
        assertThat(sharedView.json().path("version").asInt()).isEqualTo(restoredVersion);
    }

    @Test
    void legacyLinksRemainUsableWhileNewLinksHaveFiniteValidatedExpiry() {
        Actor owner = registerAndLogin();
        String id = createDiagramId(owner);
        JsonNode share = createShare(owner, id, "view");
        assertThat(Instant.parse(share.path("expiresAt").asText()))
                .isBetween(clock.instant().plusSeconds(7 * 86400 - 1), clock.instant().plusSeconds(7 * 86400 + 1));
        assertError(post(API + "/diagrams/" + id + "/shares").as(owner)
                .json(obj("role", "view", "expiresAt", clock.instant().toString())).send(), 400);
        assertError(post(API + "/diagrams/" + id + "/shares").as(owner)
                .json(obj("role", "view", "expiresAt", "not-a-date")).send(), 400);
        jdbc.update("update diagram_shares set expires_at = null where id = ?",
                java.util.UUID.fromString(share.path("id").asText()));
        assertThat(items(get(API + "/diagrams/" + id + "/shares").as(owner).send().json()).get(0)
                .path("expiresAt").isNull()).isTrue();
        assertThat(items(get(API + "/diagrams/" + id + "/shares?status=active").as(owner).send().json())).hasSize(1);
        assertThat(items(get(API + "/diagrams/" + id + "/shares?status=expired").as(owner).send().json())).isEmpty();
        String token = share.path("shareToken").asText();
        assertStatus(get(API + "/shares/" + token).send(), 200);
        clock.now = clock.instant().plusSeconds(8 * 86400);
        assertStatus(get(API + "/shares/" + token).send(), 200);
        assertStatus(get(API + "/diagrams/" + id).share(token).send(), 200);
    }

    @TestConfiguration
    static class ClockConfiguration {
        @Bean
        @Primary
        AdjustableClock adjustableClock() {
            return new AdjustableClock();
        }
    }

    static final class AdjustableClock extends Clock {
        private volatile Instant now = Instant.now();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
