package ru.bank.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.bank.support.SignedRequestBuilder.NONCE_HEADER;
import static ru.bank.support.SignedRequestBuilder.SIGNATURE_HEADER;
import static ru.bank.support.SignedRequestBuilder.TIMESTAMP_HEADER;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.support.MutableClock;
import ru.bank.support.SignedRequestBuilder;
import ru.bank.support.TestProps;
import ru.bank.support.TestUsers;
import ru.bank.user.Role;
import ru.bank.user.UserRepository;

class HmacSignatureFilterTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final long SKEW_SECONDS = TestProps.HMAC_SKEW.toSeconds();
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final String CONFIRM_URI = "/api/transfers/123e4567-e89b-12d3-a456-426614174000/confirm";

    private final UUID userId = UUID.randomUUID();
    private final String secret = "hmac-secret-" + userId;
    private final UserRepository users = mock(UserRepository.class);
    private final NonceStore nonces = mock(NonceStore.class);
    private final AuditService audit = mock(AuditService.class);
    private final MutableClock clock = new MutableClock(NOW);
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain chain = new MockFilterChain();

    private HmacSignatureFilter filter;

    @BeforeEach
    void setUp() {
        filter = new HmacSignatureFilter(users, nonces, audit, clock, TestProps.defaults());
        when(users.findById(userId)).thenReturn(Optional.of(TestUsers.withId(userId, Role.CUSTOMER, secret)));
        when(nonces.register(eq(userId), anyString(), any(Instant.class))).thenReturn(true);
        authenticateAs(userId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private SignedRequestBuilder signedRequest() {
        return SignedRequestBuilder.signedWith(secret, NOW);
    }

    private void authenticateAs(UUID subject) {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "HS256").subject(subject.toString()).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private void filter(MockHttpServletRequest request) throws ServletException, IOException {
        filter.doFilter(request, response, chain);
    }

    private boolean forwarded() {
        return chain.getRequest() != null;
    }

    private void assertRejected(String reason) throws Exception {
        assertThat(forwarded()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        assertThat(response.getContentAsString()).contains("\"code\":\"" + reason + "\"");
        verify(audit).record(eq(AuditEventType.SECURITY_HMAC_REJECTED), eq(userId.toString()), isNull(),
                eq(Map.<String, Object>of("reason", reason)));
    }

    static Stream<Long> timestampOffsetsOutsideAllowedSkew() {
        return LongStream.of(-(SKEW_SECONDS + 1), SKEW_SECONDS + 1).boxed();
    }

    static Stream<Long> timestampOffsetsWithinAllowedSkew() {
        return LongStream.of(-SKEW_SECONDS, -1, 0, 1, SKEW_SECONDS).boxed();
    }

    static Stream<String> invalidNonces() {
        return Stream.of("short", "a".repeat(65), "contains spaces 1234567", "slash/in/the/nonce123", "unicode-\u00E9-nonce-1234567");
    }

    @Test
    void validSignedRequestIsForwarded() throws Exception {
        filter(signedRequest().build());

        assertThat(forwarded()).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        verify(audit, never()).record(anyString(), anyString(), any(), any());
    }

    @Test
    void validSignedConfirmRequestIsForwarded() throws Exception {
        filter(signedRequest().uri(CONFIRM_URI).build());

        assertThat(forwarded()).isTrue();
    }

    @Test
    void forwardedRequestBodyCanStillBeRead() throws Exception {
        byte[] body = "{\"amount\":\"250.00\"}".getBytes();

        filter(signedRequest().body(body).build());

        assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(body);
    }

    @Test
    void signatureInUpperCaseIsAccepted() throws Exception {
        filter(signedRequest().upperCaseSignature().build());

        assertThat(forwarded()).isTrue();
    }

    @Test
    void nonceIsRegisteredForAuthenticatedUserWithCurrentTime() throws Exception {
        filter(signedRequest().nonce("registered-nonce-0001").build());

        verify(nonces).register(userId, "registered-nonce-0001", NOW);
    }

    @ParameterizedTest
    @CsvSource({
            "GET,  /api/transfers",
            "PUT,  /api/transfers",
            "POST, /api/accounts",
            "POST, /api/transfers/not-a-uuid",
            "POST, /api/transfers/123e4567-e89b-12d3-a456-426614174000/cancel",
            "POST, /api/transfers/123e4567-e89b-12d3-a456-426614174000/confirm/extra"
    })
    void requestsOutsideProtectedScopeAreNotChecked(String method, String uri) throws Exception {
        filter(new MockHttpServletRequest(method, uri));

        assertThat(forwarded()).isTrue();
        verifyNoInteractions(nonces, audit, users);
    }

    @Test
    void requestWithoutJwtAuthenticationIsForwardedWithoutChecks() throws Exception {
        SecurityContextHolder.clearContext();

        filter(new MockHttpServletRequest("POST", "/api/transfers"));

        assertThat(forwarded()).isTrue();
        verifyNoInteractions(nonces, audit, users);
    }

    @ParameterizedTest
    @ValueSource(strings = {TIMESTAMP_HEADER, NONCE_HEADER, SIGNATURE_HEADER})
    void missingSignatureHeaderIsRejected(String header) throws Exception {
        filter(signedRequest().without(header).build());

        assertRejected("HMAC_HEADERS_MISSING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "12.5", "", "1e3", "0x10"})
    void nonNumericTimestampIsRejected(String timestamp) throws Exception {
        filter(signedRequest().timestamp(timestamp).build());

        assertRejected("HMAC_TIMESTAMP_INVALID");
    }

    @ParameterizedTest
    @MethodSource("timestampOffsetsOutsideAllowedSkew")
    void timestampOutsideAllowedSkewIsRejected(long offsetSeconds) throws Exception {
        filter(signedRequest().timestamp(NOW.getEpochSecond() + offsetSeconds).build());

        assertRejected("HMAC_TIMESTAMP_SKEW");
    }

    @ParameterizedTest
    @MethodSource("timestampOffsetsWithinAllowedSkew")
    void timestampWithinAllowedSkewIsAccepted(long offsetSeconds) throws Exception {
        filter(signedRequest().timestamp(NOW.getEpochSecond() + offsetSeconds).build());

        assertThat(forwarded()).isTrue();
    }

    @Test
    void timestampIsComparedWithTheCurrentClockTime() throws Exception {
        MockHttpServletRequest request = signedRequest().build();
        clock.advance(TestProps.HMAC_SKEW.plusSeconds(1));

        filter(request);

        assertRejected("HMAC_TIMESTAMP_SKEW");
    }

    @ParameterizedTest
    @MethodSource("invalidNonces")
    void malformedNonceIsRejected(String nonce) throws Exception {
        filter(signedRequest().nonce(nonce).build());

        assertRejected("HMAC_NONCE_INVALID");
    }

    @Test
    void unknownUserIsRejected() throws Exception {
        when(users.findById(userId)).thenReturn(Optional.empty());

        filter(signedRequest().build());

        assertRejected("HMAC_USER_UNKNOWN");
    }

    @Test
    void modifiedBodyIsRejected() throws Exception {
        filter(signedRequest().sentBody("{\"amount\":\"999999.00\"}".getBytes()).build());

        assertRejected("HMAC_SIGNATURE_INVALID");
    }

    @Test
    void signatureCreatedForAnotherPathIsRejected() throws Exception {
        filter(signedRequest().uri(CONFIRM_URI).sentUri("/api/transfers").build());

        assertRejected("HMAC_SIGNATURE_INVALID");
    }

    @Test
    void signatureCreatedWithAnotherSecretIsRejected() throws Exception {
        filter(signedRequest().secret("another-secret").build());

        assertRejected("HMAC_SIGNATURE_INVALID");
    }

    @Test
    void modifiedTimestampHeaderIsRejected() throws Exception {
        filter(signedRequest().sentTimestamp(NOW.getEpochSecond() + 1).build());

        assertRejected("HMAC_SIGNATURE_INVALID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-hex", "0000000000000000000000000000000000000000000000000000000000000000"})
    void garbledSignatureIsRejected(String signature) throws Exception {
        filter(signedRequest().signature(signature).build());

        assertRejected("HMAC_SIGNATURE_INVALID");
    }

    @Test
    void nonceIsNotRegisteredWhenSignatureIsInvalid() throws Exception {
        filter(signedRequest().secret("another-secret").build());

        verifyNoInteractions(nonces);
    }

    @Test
    void replayedNonceIsRejected() throws Exception {
        when(nonces.register(eq(userId), anyString(), any(Instant.class))).thenReturn(false);

        filter(signedRequest().build());

        assertRejected("HMAC_REPLAY_DETECTED");
    }

    @Test
    void bodyAtSizeLimitIsAccepted() throws Exception {
        filter(signedRequest().body(new byte[MAX_BODY_BYTES]).build());

        assertThat(forwarded()).isTrue();
    }

    @Test
    void bodyAboveSizeLimitIsRejectedWithPayloadTooLarge() throws Exception {
        filter(signedRequest().body(new byte[MAX_BODY_BYTES + 1]).build());

        assertThat(forwarded()).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("\"code\":\"BODY_TOO_LARGE\"");
        verifyNoInteractions(nonces, audit);
    }
}
