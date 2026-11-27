package ru.bank.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.common.Crypto;
import ru.bank.config.AppProperties;
import ru.bank.user.User;
import ru.bank.user.UserRepository;

/**
 * Подпись денежных запросов (создание и подтверждение перевода).
 * Заголовки: X-Timestamp (epoch sec), X-Nonce (одноразовый), X-Signature (hex).
 * signature = HMAC-SHA256(secret, timestamp \n nonce \n METHOD \n path \n sha256hex(body)).
 * JWT отвечает на вопрос "кто ты", подпись - "запрос не изменён и не воспроизведён".
 * Выполняется после BearerTokenAuthenticationFilter, т.к. секрет привязан к пользователю.
 */
public class HmacSignatureFilter extends OncePerRequestFilter {

    private static final Pattern PROTECTED_PATH = Pattern.compile("^/api/transfers(/[0-9a-fA-F-]{36}/confirm)?$");
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{16,64}");
    private static final int MAX_BODY = 16 * 1024;

    private final UserRepository users;
    private final NonceStore nonces;
    private final AuditService audit;
    private final Clock clock;
    private final long skewSeconds;

    public HmacSignatureFilter(UserRepository users, NonceStore nonces, AuditService audit, Clock clock, AppProperties props) {
        this.users = users;
        this.nonces = nonces;
        this.audit = audit;
        this.clock = clock;
        this.skewSeconds = props.security().hmacSkew().getSeconds();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !PROTECTED_PATH.matcher(request.getRequestURI()).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwtAuth)) {
            chain.doFilter(request, response); // без JWT запрос отклонит сама цепочка безопасности (401)
            return;
        }
        UUID userId = UUID.fromString(jwtAuth.getToken().getSubject());

        if (request.getContentLengthLong() > MAX_BODY) {
            FilterResponses.write(response, 413, "BODY_TOO_LARGE", "Request body too large");
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            FilterResponses.write(response, 413, "BODY_TOO_LARGE", "Request body too large");
            return;
        }

        String timestamp = request.getHeader("X-Timestamp");
        String nonce = request.getHeader("X-Nonce");
        String signature = request.getHeader("X-Signature");
        if (timestamp == null || nonce == null || signature == null) {
            reject(response, userId, "HMAC_HEADERS_MISSING");
            return;
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            reject(response, userId, "HMAC_TIMESTAMP_INVALID");
            return;
        }
        Instant now = Instant.now(clock);
        if (Math.abs(now.getEpochSecond() - ts) > skewSeconds) {
            reject(response, userId, "HMAC_TIMESTAMP_SKEW");
            return;
        }
        if (!NONCE.matcher(nonce).matches()) {
            reject(response, userId, "HMAC_NONCE_INVALID");
            return;
        }
        User user = users.findById(userId).orElse(null);
        if (user == null) {
            reject(response, userId, "HMAC_USER_UNKNOWN");
            return;
        }
        String canonical = String.join("\n", timestamp, nonce, request.getMethod(),
                request.getRequestURI(), Crypto.sha256Hex(body));
        String expected = Crypto.hmacSha256Hex(user.getHmacSecret().getBytes(StandardCharsets.UTF_8), canonical);
        if (!Crypto.constantTimeEquals(expected, signature.toLowerCase())) {
            reject(response, userId, "HMAC_SIGNATURE_INVALID");
            return;
        }
        // nonce регистрируем только после валидной подписи, иначе можно забивать таблицу мусором
        if (!nonces.register(userId, nonce, now)) {
            reject(response, userId, "HMAC_REPLAY_DETECTED");
            return;
        }
        chain.doFilter(new CachedBodyRequestWrapper(request, body), response);
    }

    private void reject(HttpServletResponse response, UUID userId, String reason) throws IOException {
        audit.record(AuditEventType.SECURITY_HMAC_REJECTED, userId.toString(), null, Map.of("reason", reason));
        FilterResponses.write(response, 401, reason, "Request signature verification failed");
    }
}
