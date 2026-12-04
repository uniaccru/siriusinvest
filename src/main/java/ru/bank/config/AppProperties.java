package ru.bank.config;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Security security,
        Otp otp,
        Risk risk,
        Antifraud antifraud,
        RateLimit rateLimit,
        Audit audit) {

    public record Security(String jwtSecret, Duration jwtTtl, String encryptionKey, String otpPepper, Duration hmacSkew) {}

    public record Otp(Duration ttl, int maxAttempts) {}

    public record Risk(
            BigDecimal challengeAmount,
            BigDecimal denyAmount,
            BigDecimal newPayeeAmount,
            BigDecimal fallbackChallengeAmount,
            Duration velocityWindow,
            int velocityChallengeCount,
            int velocityDenyCount,
            double mlChallengeScore,
            double mlDenyScore) {}

    public record Antifraud(String mode, String url, Duration timeout, boolean observeOnly) {}

    public record RateLimit(int capacity, int refillPerSecond, int loginCapacity, int loginRefillPerMinute) {}

    public record Audit(long pollMs, int batchSize) {}
}
