package ru.bank.security;

import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.common.ApiException;
import ru.bank.user.Role;
import ru.bank.user.User;
import ru.bank.user.UserRepository;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final AuditService audit;
    /** Для выравнивания времени ответа, когда пользователь не найден (защита от перебора логинов). */
    private final String dummyHash;

    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt, AuditService audit) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
        this.audit = audit;
        this.dummyHash = encoder.encode("dummy-password");
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest req) {
        User user = users.findByUsername(req.username()).orElse(null);
        boolean passwordOk = encoder.matches(req.password(), user != null ? user.getPasswordHash() : dummyHash);
        if (user == null || !passwordOk || user.getRole() == Role.SYSTEM) {
            audit.record(AuditEventType.LOGIN_FAILED, abbreviate(req.username()), null, Map.of());
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid username or password");
        }
        audit.record(AuditEventType.LOGIN_OK, user.getId().toString(), null, Map.of());
        return new TokenResponse(jwt.issue(user), "Bearer", jwt.ttlSeconds());
    }

    private static String abbreviate(String s) {
        return s.length() <= 64 ? s : s.substring(0, 64);
    }
}
