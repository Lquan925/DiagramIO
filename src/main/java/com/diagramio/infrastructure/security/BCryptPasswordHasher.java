package com.diagramio.infrastructure.security;

import com.diagramio.domain.auth.PasswordHasher;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/** Cài đặt PasswordHasher bằng BCrypt với strength mặc định 10, khớp hash tài khoản mẫu ở V2. */
@Component
public class BCryptPasswordHasher implements PasswordHasher {

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    @Override
    @Bulkhead(name = "bcrypt", type = Bulkhead.Type.SEMAPHORE)
    public String hash(String rawPassword) {
        return encoder.encode(rawPassword);
    }

    @Override
    @Bulkhead(name = "bcrypt", type = Bulkhead.Type.SEMAPHORE)
    public boolean matches(String rawPassword, String passwordHash) {
        return encoder.matches(rawPassword, passwordHash);
    }
}
