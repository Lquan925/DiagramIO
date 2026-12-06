package com.diagramio.domain.user;

import com.diagramio.domain.TransactionRunner;
import com.diagramio.domain.auth.PasswordHasher;
import com.diagramio.domain.auth.RefreshTokenRepository;
import com.diagramio.domain.exception.InvalidInputException;
import com.diagramio.domain.exception.NotFoundException;
import java.time.Clock;
import java.util.UUID;

/** Nghiệp vụ tài khoản của người đang đăng nhập: xem thông tin, đổi mật khẩu. */
public class UserService {

    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TransactionRunner transactionRunner;
    private final Clock clock;

    public UserService(UserRepository userRepository, PasswordHasher passwordHasher,
                       RefreshTokenRepository refreshTokenRepository, TransactionRunner transactionRunner,
                       Clock clock) {
        this.userRepository = userRepository;
        this.passwordHasher = passwordHasher;
        this.refreshTokenRepository = refreshTokenRepository;
        this.transactionRunner = transactionRunner;
        this.clock = clock;
    }

    public User getById(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User not found"));
    }

    public void changePassword(UUID userId, String currentPassword, String newPassword) {
        transactionRunner.inTransaction(() -> {
            // Login và refresh cũng khóa user trước khi phát token mới.
            User user = userRepository.findByIdWithLock(userId)
                    .orElseThrow(() -> new NotFoundException("User not found"));
            if (!passwordHasher.matches(currentPassword, user.passwordHash())) {
                throw new InvalidInputException("Current password is incorrect");
            }
            userRepository.save(user.withPasswordHash(passwordHasher.hash(newPassword)));
            refreshTokenRepository.revokeByUserId(userId, clock.instant());
            return null;
        });
    }
}
