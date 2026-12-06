package com.diagramio.domain.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.exception.ConflictException;
import com.diagramio.domain.exception.UnauthorizedException;
import com.diagramio.domain.user.User;
import com.diagramio.domain.user.UserRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AuthServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-22T10:00:00Z");
    private static final User USER = new User(UUID.randomUUID(), "uet", "uet@gmail.com", "hashed:secret",
            NOW.minus(Duration.ofDays(30)));

    private UserRepository userRepository;
    private RefreshTokenRepository refreshTokenRepository;
    private AuthService authService;

    // Runner giả: chạy thẳng khối code, đồng thời ghi lại để kiểm tra transaction được dùng đúng chỗ
    private int transactionsStarted;
    private boolean insideTransaction;
    private final List<Boolean> refreshTokenSavedInsideTransaction = new ArrayList<>();
    private final TransactionRunner recordingTransaction = new TransactionRunner() {
        @Override
        public <T> T inTransaction(Supplier<T> work) {
            transactionsStarted++;
            insideTransaction = true;
            try {
                return work.get();
            } finally {
                insideTransaction = false;
            }
        }
    };

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        refreshTokenRepository = mock(RefreshTokenRepository.class);
        PasswordHasher passwordHasher = new PasswordHasher() {
            @Override
            public String hash(String rawPassword) {
                return "hashed:" + rawPassword;
            }

            @Override
            public boolean matches(String rawPassword, String passwordHash) {
                return passwordHash.equals("hashed:" + rawPassword);
            }
        };
        TokenIssuer tokenIssuer = user -> "access-for-" + user.username();
        authService = new AuthService(userRepository, refreshTokenRepository, passwordHasher, tokenIssuer,
                recordingTransaction, Duration.ofDays(7), Clock.fixed(NOW, ZoneOffset.UTC));

        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(refreshTokenRepository.save(any())).thenAnswer(inv -> {
            refreshTokenSavedInsideTransaction.add(insideTransaction);
            return inv.getArgument(0);
        });
    }

    // ---- register ----

    @Test
    void registerHashesPasswordAndNormalizesEmail() {
        User created = authService.register("minh", "  Minh@Gmail.COM ", "secret123");

        assertThat(created.id()).isNotNull();
        assertThat(created.email()).isEqualTo("minh@gmail.com");
        assertThat(created.passwordHash()).isEqualTo("hashed:secret123");
        assertThat(created.createdAt()).isEqualTo(NOW);
    }

    @Test
    void registerRejectsDuplicateEmail() {
        when(userRepository.existsByEmail("uet@gmail.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register("other", "uet@gmail.com", "secret123"))
                .isInstanceOf(ConflictException.class);
        verify(userRepository, never()).save(any());
    }

    @Test
    void registerRejectsDuplicateUsername() {
        when(userRepository.existsByUsername("uet")).thenReturn(true);

        assertThatThrownBy(() -> authService.register("uet", "new@gmail.com", "secret123"))
                .isInstanceOf(ConflictException.class);
    }

    // ---- login ----

    @Test
    void loginReturnsTokensAndStoresOnlyHashOfRefreshToken() {
        when(userRepository.findByEmailWithLock("uet@gmail.com")).thenReturn(Optional.of(USER));

        AuthTokens tokens = authService.login("UET@gmail.com", "secret");

        assertThat(tokens.accessToken()).isEqualTo("access-for-uet");
        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(saved.capture());
        assertThat(saved.getValue().tokenHash())
                .isNotEqualTo(tokens.refreshToken())
                .isEqualTo(AuthService.hash(tokens.refreshToken()));
        assertThat(saved.getValue().userId()).isEqualTo(USER.id());
        assertThat(saved.getValue().expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(saved.getValue().revoked()).isFalse();
    }

    @Test
    void loginRejectsWrongPassword() {
        when(userRepository.findByEmailWithLock("uet@gmail.com")).thenReturn(Optional.of(USER));

        assertThatThrownBy(() -> authService.login("uet@gmail.com", "wrong"))
                .isInstanceOf(UnauthorizedException.class);
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void loginRejectsUnknownEmail() {
        when(userRepository.findByEmailWithLock(any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.login("nobody@gmail.com", "secret"))
                .isInstanceOf(UnauthorizedException.class);
    }

    // ---- refresh ----

    @Test
    void refreshRevokesOldTokenAndIssuesNewOne() {
        RefreshToken stored = storedToken("old-token", NOW.plusSeconds(60), false);
        when(userRepository.findByIdWithLock(USER.id())).thenReturn(Optional.of(USER));

        AuthTokens tokens = authService.refresh("old-token");

        assertThat(tokens.refreshToken()).isNotEqualTo("old-token");
        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository, times(2)).save(saved.capture());
        List<RefreshToken> all = saved.getAllValues();
        assertThat(all.get(0).id()).isEqualTo(stored.id());
        assertThat(all.get(0).revoked()).isTrue();
        assertThat(all.get(1).tokenHash()).isEqualTo(AuthService.hash(tokens.refreshToken()));
        assertThat(all.get(1).revoked()).isFalse();
    }

    @Test
    void refreshRevokesAndSavesInsideOneTransaction() {
        storedToken("old-token", NOW.plusSeconds(60), false);
        when(userRepository.findByIdWithLock(USER.id())).thenReturn(Optional.of(USER));

        authService.refresh("old-token");

        assertThat(transactionsStarted).isEqualTo(1);
        // cả hai lần ghi (thu hồi token cũ, lưu token mới) đều nằm trong transaction
        assertThat(refreshTokenSavedInsideTransaction).containsExactly(true, true);
    }

    @Test
    void loginSerializesCredentialCheckAndTokenIssuanceWithPasswordChanges() {
        when(userRepository.findByEmailWithLock("uet@gmail.com")).thenAnswer(invocation -> {
            assertThat(insideTransaction).isTrue();
            return Optional.of(USER);
        });

        authService.login("uet@gmail.com", "secret");

        assertThat(transactionsStarted).isEqualTo(1);
        assertThat(refreshTokenSavedInsideTransaction).containsExactly(true);
        var calls = inOrder(userRepository, refreshTokenRepository);
        calls.verify(userRepository).findByEmailWithLock("uet@gmail.com");
        calls.verify(refreshTokenRepository).save(any());
    }

    @Test
    void refreshRejectsRevokedToken() {
        storedToken("old-token", NOW.plusSeconds(60), true);

        assertThatThrownBy(() -> authService.refresh("old-token"))
                .isInstanceOf(UnauthorizedException.class);
        verify(refreshTokenRepository, never()).save(any());
        verify(refreshTokenRepository, never()).revokeFamily(any(), any());
    }

    @Test
    void refreshRejectsRevokedTokenBeyondLeewayRevokesEntireFamily() {
        UUID familyId = UUID.randomUUID();
        RefreshToken token = new RefreshToken(UUID.randomUUID(), USER.id(), AuthService.hash("hacked-token"),
                NOW.plus(Duration.ofDays(1)), true, familyId, NOW.minusSeconds(10));
        stubRefreshToken(token);

        assertThatThrownBy(() -> authService.refresh("hacked-token"))
                .isInstanceOf(UnauthorizedException.class);

        verify(refreshTokenRepository).revokeFamily(org.mockito.ArgumentMatchers.eq(familyId), org.mockito.ArgumentMatchers.eq(NOW));
    }

    @Test
    void refreshRejectsRevokedTokenWithinLeewayWithoutRevokingFamily() {
        UUID familyId = UUID.randomUUID();
        // Token bị thu hồi chỉ 2 giây trước (trong khoảng leeway 5 giây, e.g. request in-flight đến chậm)
        RefreshToken token = new RefreshToken(UUID.randomUUID(), USER.id(), AuthService.hash("inflight-token"),
                NOW.plus(Duration.ofDays(1)), true, familyId, NOW.minusSeconds(2));
        stubRefreshToken(token);

        assertThatThrownBy(() -> authService.refresh("inflight-token"))
                .isInstanceOf(UnauthorizedException.class);

        // Khẳng định: Không gọi revokeFamily vì vẫn còn trong thời gian ân hạn leeway
        verify(refreshTokenRepository, never()).revokeFamily(any(), any());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void refreshCommitsFamilyRevocationBeforeThrowingUnauthorized() {
        UUID familyId = UUID.randomUUID();
        RefreshToken token = new RefreshToken(UUID.randomUUID(), USER.id(), AuthService.hash("hacked-token"),
                NOW.plus(Duration.ofDays(1)), true, familyId, NOW.minusSeconds(10));
        RefreshTokenRepository repo = mock(RefreshTokenRepository.class);
        when(repo.findUserIdByTokenHash(AuthService.hash("hacked-token"))).thenReturn(Optional.of(USER.id()));
        when(userRepository.findByIdWithLock(USER.id())).thenReturn(Optional.of(USER));
        when(repo.findByTokenHashWithLock(AuthService.hash("hacked-token"))).thenReturn(Optional.of(token));

        List<Boolean> committed = new ArrayList<>();
        TransactionRunner rollbackAwareRunner = new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                try {
                    T result = work.get();
                    committed.add(true);
                    return result;
                } catch (RuntimeException ex) {
                    committed.add(false); // rollback như Spring TransactionTemplate
                    throw ex;
                }
            }
        };

        AuthService service = new AuthService(userRepository, repo,
                new PasswordHasher() {
                    @Override
                    public String hash(String rawPassword) {
                        return rawPassword;
                    }

                    @Override
                    public boolean matches(String rawPassword, String passwordHash) {
                        return true;
                    }
                },
                user -> "access", rollbackAwareRunner, Duration.ofDays(7), Clock.fixed(NOW, ZoneOffset.UTC));

        assertThatThrownBy(() -> service.refresh("hacked-token"))
                .isInstanceOf(UnauthorizedException.class);

        verify(repo).revokeFamily(familyId, NOW);
        assertThat(committed).containsExactly(true);
    }

    @Test
    void refreshPreservesFamilyId() {
        UUID familyId = UUID.randomUUID();
        RefreshToken token = new RefreshToken(UUID.randomUUID(), USER.id(), AuthService.hash("parent-token"),
                NOW.plus(Duration.ofDays(1)), false, familyId, null);
        stubRefreshToken(token);
        when(userRepository.findByIdWithLock(USER.id())).thenReturn(Optional.of(USER));

        authService.refresh("parent-token");

        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository, times(2)).save(saved.capture());
        RefreshToken childToken = saved.getAllValues().get(1);
        assertThat(childToken.familyId()).isEqualTo(familyId);
    }

    @Test
    void refreshRejectsExpiredToken() {
        storedToken("old-token", NOW.minusSeconds(1), false);

        assertThatThrownBy(() -> authService.refresh("old-token"))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void refreshRejectsUnknownToken() {
        when(refreshTokenRepository.findUserIdByTokenHash(any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.refresh("made-up"))
                .isInstanceOf(UnauthorizedException.class);
        verify(userRepository, never()).findByIdWithLock(any());
        verify(refreshTokenRepository, never()).findByTokenHashWithLock(any());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void refreshRejectsWhenUserDisappearsBeforeLock() {
        storedToken("old-token", NOW.plusSeconds(60), false);
        when(userRepository.findByIdWithLock(USER.id())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.refresh("old-token"))
                .isInstanceOf(UnauthorizedException.class);

        verify(refreshTokenRepository, never()).findByTokenHashWithLock(any());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void refreshRechecksTokenAfterLockingUser() {
        storedToken("old-token", NOW.plusSeconds(60), false);
        when(refreshTokenRepository.findByTokenHashWithLock(AuthService.hash("old-token")))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.refresh("old-token"))
                .isInstanceOf(UnauthorizedException.class);

        verify(userRepository).findByIdWithLock(USER.id());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void refreshLocksUserBeforeTokenToSerializeWithPasswordChanges() {
        storedToken("locked-token", NOW.plusSeconds(60), false);
        when(userRepository.findByIdWithLock(USER.id())).thenAnswer(invocation -> {
            assertThat(insideTransaction).isTrue();
            return Optional.of(USER);
        });

        authService.refresh("locked-token");

        var calls = inOrder(refreshTokenRepository, userRepository);
        calls.verify(refreshTokenRepository).findUserIdByTokenHash(AuthService.hash("locked-token"));
        calls.verify(userRepository).findByIdWithLock(USER.id());
        calls.verify(refreshTokenRepository).findByTokenHashWithLock(AuthService.hash("locked-token"));
        assertThat(transactionsStarted).isEqualTo(1);
    }

    // ---- logout ----

    @Test
    void logoutRevokesOwnToken() {
        RefreshToken stored = storedToken("my-token", NOW.plusSeconds(60), false);

        authService.logout(USER.id(), "my-token");

        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(saved.capture());
        assertThat(saved.getValue().id()).isEqualTo(stored.id());
        assertThat(saved.getValue().revoked()).isTrue();
    }

    @Test
    void logoutIgnoresTokenOfAnotherUser() {
        storedToken("my-token", NOW.plusSeconds(60), false);

        authService.logout(UUID.randomUUID(), "my-token");

        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void logoutWithUnknownTokenDoesNothing() {
        when(refreshTokenRepository.findByTokenHash(any())).thenReturn(Optional.empty());

        authService.logout(USER.id(), "made-up");

        verify(refreshTokenRepository, never()).save(any());
    }

    private RefreshToken storedToken(String rawToken, Instant expiresAt, boolean revoked) {
        RefreshToken token = new RefreshToken(UUID.randomUUID(), USER.id(), AuthService.hash(rawToken),
                expiresAt, revoked);
        when(refreshTokenRepository.findByTokenHash(AuthService.hash(rawToken))).thenReturn(Optional.of(token));
        stubRefreshToken(token);
        return token;
    }

    private void stubRefreshToken(RefreshToken token) {
        when(refreshTokenRepository.findUserIdByTokenHash(token.tokenHash())).thenReturn(Optional.of(token.userId()));
        when(userRepository.findByIdWithLock(token.userId())).thenReturn(Optional.of(USER));
        when(refreshTokenRepository.findByTokenHashWithLock(token.tokenHash())).thenReturn(Optional.of(token));
    }
}
