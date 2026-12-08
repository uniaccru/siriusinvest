package ru.bank.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import ru.bank.config.AppProperties;
import ru.bank.support.TestProps;
import ru.bank.support.TestUsers;
import ru.bank.user.Role;
import ru.bank.user.User;

class JwtServiceTest {

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    private final AppProperties props = TestProps.defaults();
    private final SecurityConfig config = new SecurityConfig();
    private final UUID userId = UUID.randomUUID();

    private SecretKey signingKey;
    private JwtDecoder decoder;
    private JwtService service;
    private User user;

    @BeforeEach
    void setUp() {
        signingKey = config.jwtSigningKey(props);
        decoder = config.jwtDecoder(signingKey);
        service = serviceSigningWith(signingKey, fixedClock(NOW));
        user = TestUsers.withId(userId, Role.CUSTOMER, "hmac-secret");
    }

    private JwtService serviceSigningWith(SecretKey key, Clock clock) {
        return new JwtService(config.jwtEncoder(key), clock, props);
    }

    private static Clock fixedClock(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    private static String replacePayloadText(String token, String from, String to) {
        String[] parts = token.split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).replace(from, to);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return parts[0] + "." + encoded + "." + parts[2];
    }

    private static String withAlgorithmNone(String token) {
        String[] parts = token.split("\\.");
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        return header + "." + parts[1] + ".";
    }

    @Test
    void issuedTokenIsAcceptedByTheApplicationDecoder() {
        String token = service.issue(user);

        assertThatCode(() -> decoder.decode(token)).doesNotThrowAnyException();
    }

    @Test
    void tokenSubjectIsTheUserId() {
        Jwt jwt = decoder.decode(service.issue(user));

        assertThat(jwt.getSubject()).isEqualTo(userId.toString());
    }

    @Test
    void tokenIssuerIsTheApplication() {
        Jwt jwt = decoder.decode(service.issue(user));

        assertThat(jwt.getClaimAsString("iss")).isEqualTo("bank-transfer");
    }

    @Test
    void tokenIsIssuedAtCurrentClockTime() {
        Jwt jwt = decoder.decode(service.issue(user));

        assertThat(jwt.getIssuedAt()).isEqualTo(NOW);
    }

    @Test
    void tokenExpiresAfterConfiguredTtl() {
        Jwt jwt = decoder.decode(service.issue(user));

        assertThat(jwt.getExpiresAt()).isEqualTo(NOW.plus(TestProps.JWT_TTL));
    }

    @Test
    void ttlSecondsReflectsConfiguredTtl() {
        assertThat(service.ttlSeconds()).isEqualTo(TestProps.JWT_TTL.getSeconds());
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void tokenCarriesExactlyTheUserRole(Role role) {
        User roleUser = TestUsers.withId(userId, role, "hmac-secret");

        Jwt jwt = decoder.decode(service.issue(roleUser));

        assertThat(jwt.getClaimAsStringList("roles")).containsExactly(role.name());
    }

    @Test
    void expiredTokenIsRejected() {
        Instant issuedLongAgo = NOW.minus(TestProps.JWT_TTL).minus(Duration.ofMinutes(5));
        String token = serviceSigningWith(signingKey, fixedClock(issuedLongAgo)).issue(user);

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void tokenSignedWithAnotherKeyIsRejected() {
        SecretKey otherKey = new SecretKeySpec("another-secret-another-secret-another-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        String token = serviceSigningWith(otherKey, fixedClock(NOW)).issue(user);

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void tokenWithModifiedPayloadIsRejected() {
        String token = replacePayloadText(service.issue(user), "\"CUSTOMER\"", "\"ADMIN\"");

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void tokenWithModifiedSubjectIsRejected() {
        String token = replacePayloadText(service.issue(user), userId.toString(), UUID.randomUUID().toString());

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void unsignedTokenWithAlgorithmNoneIsRejected() {
        String token = withAlgorithmNone(service.issue(user));

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenSignedWithDifferentHmacAlgorithmIsRejected() throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS512), new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .expirationTime(Date.from(Instant.now().plus(Duration.ofMinutes(10))))
                .build());
        jwt.sign(new MACSigner(TestProps.JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        String token = jwt.serialize();

        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(BadJwtException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-token", "a.b.c", "...", "header.payload"})
    void malformedTokenIsRejected(String token) {
        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 31})
    void signingKeyShorterThan32BytesIsRejected(int length) {
        AppProperties shortSecret = TestProps.withSecurity(
                TestProps.security("a".repeat(length), TestProps.ENCRYPTION_KEY, TestProps.OTP_PEPPER));

        assertThatThrownBy(() -> config.jwtSigningKey(shortSecret))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }

    @ParameterizedTest
    @ValueSource(ints = {32, 33, 64})
    void signingKeyOfAtLeast32BytesIsAccepted(int length) {
        AppProperties validSecret = TestProps.withSecurity(
                TestProps.security("a".repeat(length), TestProps.ENCRYPTION_KEY, TestProps.OTP_PEPPER));

        assertThat(config.jwtSigningKey(validSecret).getEncoded()).hasSize(length);
    }
}
