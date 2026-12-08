package ru.bank.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import ru.bank.support.TestProps;

class RateLimitFilterTest {

    private static final int GENERAL_CAPACITY = 3;
    private static final int LOGIN_CAPACITY = 2;
    private static final String CLIENT_A = "10.0.0.1";
    private static final String CLIENT_B = "10.0.0.2";
    private static final String GENERAL_URI = "/api/accounts";
    private static final String LOGIN_URI = "/api/auth/login";

    private RateLimitFilter filter;
    private AtomicInteger forwardedRequests;

    @BeforeEach
    void setUp() {
        filter = new RateLimitFilter(TestProps.withRateLimit(
                TestProps.rateLimit(GENERAL_CAPACITY, 0, LOGIN_CAPACITY, 0)));
        forwardedRequests = new AtomicInteger();
    }

    private MockHttpServletResponse call(String clientIp, String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setRemoteAddr(clientIp);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> forwardedRequests.incrementAndGet());
        return response;
    }

    private void callTimes(int times, String clientIp, String uri) throws Exception {
        for (int i = 0; i < times; i++) {
            call(clientIp, uri);
        }
    }

    @Test
    void requestsWithinCapacityAreForwarded() throws Exception {
        callTimes(GENERAL_CAPACITY, CLIENT_A, GENERAL_URI);

        assertThat(forwardedRequests.get()).isEqualTo(GENERAL_CAPACITY);
    }

    @Test
    void requestAboveCapacityIsRejectedWithTooManyRequests() throws Exception {
        callTimes(GENERAL_CAPACITY, CLIENT_A, GENERAL_URI);

        MockHttpServletResponse response = call(CLIENT_A, GENERAL_URI);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getContentType()).startsWith("application/problem+json");
        assertThat(response.getContentAsString()).contains("\"code\":\"RATE_LIMITED\"");
    }

    @Test
    void rejectedRequestIsNotForwarded() throws Exception {
        callTimes(GENERAL_CAPACITY + 2, CLIENT_A, GENERAL_URI);

        assertThat(forwardedRequests.get()).isEqualTo(GENERAL_CAPACITY);
    }

    @Test
    void limitIsTrackedSeparatelyForEachClientAddress() throws Exception {
        callTimes(GENERAL_CAPACITY, CLIENT_A, GENERAL_URI);

        MockHttpServletResponse response = call(CLIENT_B, GENERAL_URI);

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/login", "/api/auth/refresh"})
    void authenticationEndpointsUseTheStricterLoginLimit(String uri) throws Exception {
        callTimes(LOGIN_CAPACITY, CLIENT_A, uri);

        assertThat(call(CLIENT_A, uri).getStatus()).isEqualTo(429);
    }

    @Test
    void exhaustedLoginLimitDoesNotBlockGeneralEndpoints() throws Exception {
        callTimes(LOGIN_CAPACITY + 1, CLIENT_A, LOGIN_URI);

        assertThat(call(CLIENT_A, GENERAL_URI).getStatus()).isEqualTo(200);
    }

    @Test
    void exhaustedGeneralLimitDoesNotBlockLogin() throws Exception {
        callTimes(GENERAL_CAPACITY + 1, CLIENT_A, GENERAL_URI);

        assertThat(call(CLIENT_A, LOGIN_URI).getStatus()).isEqualTo(200);
    }

    @Test
    void pathWithoutTrailingSlashAfterAuthIsNotSubjectToTheLoginLimit() throws Exception {
        callTimes(LOGIN_CAPACITY + 1, CLIENT_A, "/api/auth");

        assertThat(forwardedRequests.get()).isEqualTo(LOGIN_CAPACITY + 1);
    }
}
