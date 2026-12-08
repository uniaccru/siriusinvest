package ru.bank.support;

import java.time.Duration;
import ru.bank.config.AppProperties;

public final class TestProps {

    public static final String JWT_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    public static final String OTP_PEPPER = "test-otp-pepper";
    public static final String ENCRYPTION_KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    public static final Duration JWT_TTL = Duration.ofMinutes(15);
    public static final Duration HMAC_SKEW = Duration.ofMinutes(5);

    private TestProps() {}

    public static AppProperties defaults() {
        return withSecurity(security(JWT_SECRET, ENCRYPTION_KEY, OTP_PEPPER));
    }

    public static AppProperties withSecurity(AppProperties.Security security) {
        return new AppProperties(security, null, null, null, rateLimit(5, 1, 2, 1), null);
    }

    public static AppProperties with(AppProperties.Otp otp, AppProperties.Risk risk, AppProperties.Antifraud antifraud) {
        return new AppProperties(security(JWT_SECRET, ENCRYPTION_KEY, OTP_PEPPER), otp, risk, antifraud,
                rateLimit(5, 1, 2, 1), null);
    }

    public static AppProperties withRateLimit(AppProperties.RateLimit rateLimit) {
        return new AppProperties(security(JWT_SECRET, ENCRYPTION_KEY, OTP_PEPPER), null, null, null, rateLimit, null);
    }

    public static AppProperties.Security security(String jwtSecret, String encryptionKey, String otpPepper) {
        return new AppProperties.Security(jwtSecret, JWT_TTL, encryptionKey, otpPepper, HMAC_SKEW);
    }

    public static AppProperties.RateLimit rateLimit(int capacity, int refillPerSecond, int loginCapacity,
                                                     int loginRefillPerMinute) {
        return new AppProperties.RateLimit(capacity, refillPerSecond, loginCapacity, loginRefillPerMinute);
    }
}
