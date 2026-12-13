package com.diagramio.infrastructure.auth;

import com.diagramio.domain.auth.RefreshToken;
import com.diagramio.domain.auth.RefreshTokenRepository;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** Cài đặt RefreshTokenRepository của domain bằng Spring Data JPA. */
@Repository
public class RefreshTokenRepositoryAdapter implements RefreshTokenRepository {

    private final RefreshTokenJpaRepository jpaRepository;

    public RefreshTokenRepositoryAdapter(RefreshTokenJpaRepository jpaRepository) {
        this.jpaRepository = jpaRepository;
    }

    @Override
    public Optional<RefreshToken> findByTokenHash(String tokenHash) {
        return jpaRepository.findByTokenHash(tokenHash).map(RefreshTokenEntity::toDomain);
    }

    @Override
    public Optional<UUID> findUserIdByTokenHash(String tokenHash) {
        return jpaRepository.findUserIdByTokenHash(tokenHash);
    }

    @Override
    public Optional<RefreshToken> findByTokenHashWithLock(String tokenHash) {
        return jpaRepository.findByTokenHashWithLock(tokenHash).map(RefreshTokenEntity::toDomain);
    }

    @Override
    public RefreshToken save(RefreshToken refreshToken) {
        return jpaRepository.save(RefreshTokenEntity.fromDomain(refreshToken)).toDomain();
    }

    @Override
    public void revokeFamily(UUID familyId, Instant now) {
        jpaRepository.revokeFamily(familyId, now);
    }

    @Override
    public void revokeByUserId(UUID userId, Instant now) {
        jpaRepository.revokeByUserId(userId, now);
    }

    @Override
    public int deleteExpiredTokensBatch(Instant expiredBefore, Instant revokedBefore, int batchSize) {
        return jpaRepository.deleteExpiredTokensBatch(expiredBefore, revokedBefore, batchSize);
    }
}
