package com.diagramio.domain.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.auth.PasswordHasher;
import com.diagramio.domain.auth.RefreshTokenRepository;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.NotFoundException;
import java.time.Clock;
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

class UserServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");
    private static final User USER = new User(UUID.randomUUID(), "uet", "uet@gmail.com", "hashed:old-pass",
            Instant.parse("2026-01-01T00:00:00Z"));

    private UserRepository userRepository;
    private RefreshTokenRepository refreshTokenRepository;
    private UserService userService;
    private int transactionsStarted;
    private boolean insideTransaction;
    private final List<Boolean> writesInsideTransaction = new ArrayList<>();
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
        userService = new UserService(userRepository, passwordHasher, refreshTokenRepository,
                recordingTransaction, Clock.fixed(NOW, ZoneOffset.UTC));
        when(userRepository.findByIdWithLock(USER.id())).thenAnswer(invocation -> {
            assertThat(insideTransaction).isTrue();
            return Optional.of(USER);
        });
        when(userRepository.save(any())).thenAnswer(invocation -> {
            writesInsideTransaction.add(insideTransaction);
            return invocation.getArgument(0);
        });
        doAnswer(invocation -> {
            writesInsideTransaction.add(insideTransaction);
            return null;
        }).when(refreshTokenRepository).revokeByUserId(any(), any());
    }

    @Test
    void getByIdReturnsUser() {
        when(userRepository.findById(USER.id())).thenReturn(Optional.of(USER));

        assertThat(userService.getById(USER.id())).isEqualTo(USER);
        assertThat(transactionsStarted).isZero();
    }

    @Test
    void getByIdThrowsWhenMissing() {
        when(userRepository.findById(any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.getById(UUID.randomUUID()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void changePasswordStoresNewHashAndRevokesAllUserSessionsAtomically() {
        userService.changePassword(USER.id(), "old-pass", "new-pass");

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        var calls = inOrder(userRepository, refreshTokenRepository);
        calls.verify(userRepository).findByIdWithLock(USER.id());
        calls.verify(userRepository).save(saved.capture());
        calls.verify(refreshTokenRepository).revokeByUserId(USER.id(), NOW);
        assertThat(saved.getValue().passwordHash()).isEqualTo("hashed:new-pass");
        assertThat(saved.getValue().id()).isEqualTo(USER.id());
        assertThat(saved.getValue().email()).isEqualTo(USER.email());
        assertThat(saved.getValue().username()).isEqualTo(USER.username());
        assertThat(saved.getValue().createdAt()).isEqualTo(USER.createdAt());
        assertThat(transactionsStarted).isEqualTo(1);
        assertThat(writesInsideTransaction).containsExactly(true, true);
        assertThat(insideTransaction).isFalse();
    }

    @Test
    void changePasswordRejectsWrongCurrentPassword() {
        assertThatThrownBy(() -> userService.changePassword(USER.id(), "wrong", "new-pass"))
                .isInstanceOf(InvalidInputException.class);
        verify(userRepository, never()).save(any());
        verify(refreshTokenRepository, never()).revokeByUserId(any(), any());
        assertThat(insideTransaction).isFalse();
    }

    @Test
    void changePasswordRejectsMissingUserWithoutRevokingTokens() {
        doReturn(Optional.empty()).when(userRepository).findByIdWithLock(USER.id());

        assertThatThrownBy(() -> userService.changePassword(USER.id(), "old-pass", "new-pass"))
                .isInstanceOf(NotFoundException.class);

        verify(userRepository, never()).save(any());
        verify(refreshTokenRepository, never()).revokeByUserId(any(), any());
    }

    @Test
    void changePasswordPropagatesSaveFailureWithoutRevokingTokens() {
        RuntimeException failure = new IllegalStateException("Password update failed");
        when(userRepository.save(any())).thenThrow(failure);

        assertThatThrownBy(() -> userService.changePassword(USER.id(), "old-pass", "new-pass"))
                .isSameAs(failure);

        verify(refreshTokenRepository, never()).revokeByUserId(any(), any());
        assertThat(transactionsStarted).isEqualTo(1);
        assertThat(insideTransaction).isFalse();
    }

    @Test
    void changePasswordPropagatesRevocationFailureToTransactionRunner() {
        RuntimeException failure = new IllegalStateException("Token revocation failed");
        doThrow(failure).when(refreshTokenRepository).revokeByUserId(USER.id(), NOW);

        assertThatThrownBy(() -> userService.changePassword(USER.id(), "old-pass", "new-pass"))
                .isSameAs(failure);

        verify(userRepository).save(any());
        verify(refreshTokenRepository).revokeByUserId(USER.id(), NOW);
        assertThat(transactionsStarted).isEqualTo(1);
        assertThat(insideTransaction).isFalse();
    }
}
