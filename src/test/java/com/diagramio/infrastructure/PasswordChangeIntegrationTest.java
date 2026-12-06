package com.diagramio.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.auth.AuthService;
import com.diagramio.domain.auth.AuthTokens;
import com.diagramio.domain.auth.PasswordHasher;
import com.diagramio.domain.auth.RefreshToken;
import com.diagramio.domain.auth.RefreshTokenRepository;
import com.diagramio.domain.exception.UnauthorizedException;
import com.diagramio.domain.user.User;
import com.diagramio.domain.user.UserRepository;
import com.diagramio.domain.user.UserService;
import com.diagramio.infrastructure.auth.RefreshTokenJpaRepository;
import com.diagramio.infrastructure.auth.RefreshTokenRepositoryAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/** PostgreSQL integration, with an isolated schema and an optional external JDBC server. */
@SpringBootTest(properties = {
        "rate-limit.auth.store=memory",
        "rate-limit.auth.max-requests=10000"
})
@AutoConfigureMockMvc
@EnabledIf("databaseAvailable")
class PasswordChangeIntegrationTest {
    private static final String OLD_PASSWORD = "Old-password-123";
    private static final String NEW_PASSWORD = "New-password-456";
    private static final String SCHEMA = "password_change_" + UUID.randomUUID().toString().replace("-", "");
    private static PostgreSQLContainer<?> postgres;
    private static String jdbcUrl;
    private static String username;
    private static String password;

    @Autowired private AuthService auth;
    @Autowired private UserService userService;
    @Autowired private UserRepository users;
    @Autowired private RefreshTokenRepository tokens;
    @Autowired private PasswordHasher hasher;
    @Autowired private TransactionRunner transactions;
    @Autowired private Clock clock;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RefreshTokenJpaRepository tokenJpa;
    @Autowired private MockMvc http;
    @Autowired private ObjectMapper json;
    private User user;

    static boolean databaseAvailable() {
        return System.getProperty("diagramio.test.jdbc-url") != null
                || DockerClientFactory.instance().isDockerAvailable();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        jdbcUrl = System.getProperty("diagramio.test.jdbc-url");
        if (jdbcUrl == null) {
            postgres = new PostgreSQLContainer<>("postgres:15-alpine");
            postgres.start();
            jdbcUrl = postgres.getJdbcUrl();
            username = postgres.getUsername();
            password = postgres.getPassword();
        } else {
            username = System.getProperty("diagramio.test.jdbc-username", "postgres");
            password = System.getProperty("diagramio.test.jdbc-password", "");
        }
        registry.add("spring.datasource.url", () -> jdbcUrl);
        registry.add("spring.datasource.username", () -> username);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @AfterAll
    static void cleanup() throws Exception {
        try {
            if (jdbcUrl != null) {
                try (var connection = DriverManager.getConnection(jdbcUrl, username, password);
                        var statement = connection.createStatement()) {
                    statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
                }
            }
        } finally {
            if (postgres != null) postgres.stop();
        }
    }

    @BeforeEach
    void registerUser() {
        user = registerUniqueUser();
    }

    @Test
    void revokesEverySessionAndFamilyWithoutChangingOtherUsersOrPriorRevocationTime() {
        AuthTokens sessionOne = auth.login(user.email(), OLD_PASSWORD);
        AuthTokens sessionTwo = auth.login(user.email(), OLD_PASSWORD);
        RefreshToken original = token(sessionOne.refreshToken());
        RefreshToken second = token(sessionTwo.refreshToken());
        assertThat(original.familyId()).isNotEqualTo(second.familyId());
        Instant priorRevocation = Instant.parse("2026-01-01T00:00:00Z");
        RefreshToken alreadyRevoked = tokens.save(new RefreshToken(UUID.randomUUID(), user.id(),
                AuthService.hash(UUID.randomUUID().toString()), clock.instant().plusSeconds(600),
                true, UUID.randomUUID(), priorRevocation));
        RefreshToken expired = tokens.save(new RefreshToken(UUID.randomUUID(), user.id(),
                AuthService.hash(UUID.randomUUID().toString()), clock.instant().minusSeconds(60),
                false, UUID.randomUUID(), null));
        User other = registerUniqueUser();
        AuthTokens otherSession = auth.login(other.email(), OLD_PASSWORD);
        RefreshToken otherBefore = token(otherSession.refreshToken());

        userService.changePassword(user.id(), OLD_PASSWORD, NEW_PASSWORD);

        assertThat(token(sessionOne.refreshToken()).revoked()).isTrue();
        assertThat(token(sessionTwo.refreshToken()).revoked()).isTrue();
        assertThat(token(sessionOne.refreshToken()).revokedAt()).isNotNull();
        assertThat(tokens.findByTokenHash(expired.tokenHash()).orElseThrow().revoked()).isTrue();
        assertThat(tokens.findByTokenHash(expired.tokenHash()).orElseThrow().revokedAt()).isNotNull();
        assertThat(tokens.findByTokenHash(alreadyRevoked.tokenHash()).orElseThrow().revokedAt())
                .isEqualTo(priorRevocation);
        assertThat(token(otherSession.refreshToken())).isEqualTo(otherBefore);
        assertThatThrownBy(() -> auth.refresh(sessionOne.refreshToken())).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> auth.refresh(sessionTwo.refreshToken())).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> auth.login(user.email(), OLD_PASSWORD)).isInstanceOf(UnauthorizedException.class);
        AuthTokens newSession = auth.login(user.email(), NEW_PASSWORD);
        assertThat(auth.refresh(newSession.refreshToken()).refreshToken()).isNotBlank();
    }

    @Test
    void passwordHashAndActualBulkRevocationRollBackTogetherWhenRevocationFails() {
        AuthTokens session = auth.login(user.email(), OLD_PASSWORD);
        String hashBefore = users.findById(user.id()).orElseThrow().passwordHash();
        RefreshToken tokenBefore = token(session.refreshToken());
        RefreshTokenRepository failingTokens = spy(new RefreshTokenRepositoryAdapter(tokenJpa));
        RuntimeException failure = new IllegalStateException("Injected failure after actual bulk revocation");
        doAnswer(invocation -> {
            tokens.revokeByUserId(invocation.getArgument(0), invocation.getArgument(1));
            throw failure;
        }).when(failingTokens).revokeByUserId(any(), any());
        UserService failingService = new UserService(users, hasher, failingTokens, transactions, clock);

        assertThatThrownBy(() -> failingService.changePassword(user.id(), OLD_PASSWORD, NEW_PASSWORD))
                .isSameAs(failure);

        assertThat(users.findById(user.id()).orElseThrow().passwordHash()).isEqualTo(hashBefore);
        assertThat(token(session.refreshToken())).isEqualTo(tokenBefore);
        assertThat(auth.refresh(session.refreshToken()).refreshToken()).isNotBlank();
    }

    @Test
    void passwordChangeSucceedsWithoutExistingRefreshSessions() {
        userService.changePassword(user.id(), OLD_PASSWORD, NEW_PASSWORD);

        assertThat(hasher.matches(NEW_PASSWORD, users.findById(user.id()).orElseThrow().passwordHash())).isTrue();
        assertThat(auth.login(user.email(), NEW_PASSWORD).refreshToken()).isNotBlank();
    }

    @Test
    void passwordChangeApiRevokesRotatedAndOtherSessionTokensButKeepsAccessJwt() throws Exception {
        AuthTokens original = auth.login(user.email(), OLD_PASSWORD);
        AuthTokens rotated = auth.refresh(original.refreshToken());
        AuthTokens otherSession = auth.login(user.email(), OLD_PASSWORD);
        User otherUser = registerUniqueUser();
        AuthTokens otherUserSession = auth.login(otherUser.email(), OLD_PASSWORD);

        http.perform(patch("/api/v1/users/me/password")
                        .header("Authorization", "Bearer " + original.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "currentPassword", OLD_PASSWORD, "newPassword", NEW_PASSWORD))))
                .andExpect(status().isNoContent());

        for (String oldToken : new String[]{original.refreshToken(), rotated.refreshToken(),
                otherSession.refreshToken()}) {
            http.perform(post("/api/v1/auth/refresh-token").contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("refreshToken", oldToken))))
                    .andExpect(status().isUnauthorized());
        }
        http.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + original.accessToken()))
                .andExpect(status().isOk());
        http.perform(post("/api/v1/auth/refresh-token").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("refreshToken", otherUserSession.refreshToken()))))
                .andExpect(status().isOk());
        assertThat(auth.refresh(auth.login(user.email(), NEW_PASSWORD).refreshToken()).refreshToken()).isNotBlank();
    }

    @Test
    void failedPasswordChangeApiLeavesPasswordAndRefreshTokenUsable() throws Exception {
        AuthTokens session = auth.login(user.email(), OLD_PASSWORD);
        for (Map<String, String> request : java.util.List.of(
                Map.of("currentPassword", "incorrect", "newPassword", NEW_PASSWORD),
                Map.of("currentPassword", OLD_PASSWORD, "newPassword", "short"))) {
            http.perform(patch("/api/v1/users/me/password")
                            .header("Authorization", "Bearer " + session.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(request)))
                    .andExpect(status().isBadRequest());
        }
        http.perform(post("/api/v1/auth/refresh-token").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("refreshToken", session.refreshToken()))))
                .andExpect(status().isOk());
        assertThat(auth.login(user.email(), OLD_PASSWORD).refreshToken()).isNotBlank();
    }

    @Test
    void passwordChangeQueuedBehindRefreshAlsoRevokesTheNewDescendant() throws Exception {
        AuthTokens session = auth.login(user.email(), OLD_PASSWORD);

        Race<AuthTokens> race = runRace(
                () -> auth.refresh(session.refreshToken()),
                () -> {
                    userService.changePassword(user.id(), OLD_PASSWORD, NEW_PASSWORD);
                    return null;
                });

        assertThat(race.waitingFailure()).isNull();
        assertThat(token(race.winningResult().refreshToken()).revoked()).isTrue();
        assertThatThrownBy(() -> auth.refresh(race.winningResult().refreshToken()))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void refreshQueuedBehindPasswordChangeCannotIssueASurvivingToken() throws Exception {
        AuthTokens session = auth.login(user.email(), OLD_PASSWORD);

        Race<Void> race = runRace(
                () -> {
                    userService.changePassword(user.id(), OLD_PASSWORD, NEW_PASSWORD);
                    return null;
                },
                () -> auth.refresh(session.refreshToken()));

        assertThat(race.waitingFailure()).isInstanceOf(UnauthorizedException.class);
        assertThat(activeTokenCount()).isZero();
    }

    @Test
    void loginWithOldPasswordQueuedBehindPasswordChangeIsRejected() throws Exception {
        Race<Void> race = runRace(
                () -> {
                    userService.changePassword(user.id(), OLD_PASSWORD, NEW_PASSWORD);
                    return null;
                },
                () -> auth.login(user.email(), OLD_PASSWORD));

        assertThat(race.waitingFailure()).isInstanceOf(UnauthorizedException.class);
        assertThat(activeTokenCount()).isZero();
        assertThat(auth.login(user.email(), NEW_PASSWORD).refreshToken()).isNotBlank();
    }

    private User registerUniqueUser() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return auth.register("pwd" + suffix, "pwd" + suffix + "@example.test", OLD_PASSWORD);
    }

    private RefreshToken token(String rawToken) {
        return tokens.findByTokenHash(AuthService.hash(rawToken)).orElseThrow();
    }

    private long activeTokenCount() {
        return jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA
                + ".refresh_tokens WHERE user_id = ? AND revoked = false", Long.class, user.id());
    }

    private record Race<T>(T winningResult, Throwable waitingFailure) {}

    /** Hold the first transaction until PostgreSQL proves the second is waiting on its row lock. */
    private <T> Race<T> runRace(Supplier<T> first, Supplier<?> second) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        CountDownLatch firstHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        var waitingPid = new java.util.concurrent.CompletableFuture<Integer>();
        try {
            var winner = pool.submit(() -> transactions.inTransaction(() -> {
                T result = first.get();
                firstHoldingLock.countDown();
                await(releaseFirst);
                return result;
            }));
            assertThat(firstHoldingLock.await(10, TimeUnit.SECONDS)).isTrue();
            var waiter = pool.submit(() -> transactions.inTransaction(() -> {
                waitingPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                return second.get();
            }));
            int pid = waitingPid.get(10, TimeUnit.SECONDS);
            boolean blocked = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                Integer count = jdbc.queryForObject("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE pid = ? AND wait_event_type = 'Lock'
                        """, Integer.class, pid);
                if (count != null && count == 1) {
                    blocked = true;
                    break;
                }
                Thread.sleep(25);
            }
            assertThat(blocked).as("Second transaction must wait on the held user row").isTrue();
            releaseFirst.countDown();
            T result = winner.get(15, TimeUnit.SECONDS);
            Throwable failure = null;
            try {
                waiter.get(15, TimeUnit.SECONDS);
            } catch (ExecutionException ex) {
                failure = ex.getCause();
            }
            return new Race<>(result, failure);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Race synchronization timed out");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Race synchronization interrupted", ex);
        }
    }
}
