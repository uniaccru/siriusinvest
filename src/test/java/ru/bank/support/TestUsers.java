package ru.bank.support;

import java.time.Instant;
import java.util.UUID;
import org.springframework.test.util.ReflectionTestUtils;
import ru.bank.user.Role;
import ru.bank.user.User;

public final class TestUsers {

    private static final Instant CREATED_AT = Instant.parse("2025-01-01T00:00:00Z");

    private TestUsers() {}

    public static User withId(UUID id, Role role, String hmacSecret) {
        User user = new User("user-" + id, "password-hash", role, "Test User", hmacSecret, CREATED_AT);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }

    public static User customer(UUID id) {
        return withId(id, Role.CUSTOMER, "hmac-secret-" + id);
    }
}
