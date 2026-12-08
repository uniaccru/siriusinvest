package ru.bank.support;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import ru.bank.config.AppProperties;
import ru.bank.risk.RiskRequest;

public final class RiskTestData {

    public static final Instant AT = Instant.parse("2026-01-01T12:00:00Z");
    public static final Duration VELOCITY_WINDOW = Duration.ofMinutes(10);
    public static final BigDecimal CHALLENGE_AMOUNT = new BigDecimal("100000");
    public static final BigDecimal DENY_AMOUNT = new BigDecimal("1000000");
    public static final BigDecimal NEW_PAYEE_AMOUNT = new BigDecimal("30000");
    public static final BigDecimal FALLBACK_CHALLENGE_AMOUNT = new BigDecimal("50000");
    public static final int VELOCITY_CHALLENGE_COUNT = 5;
    public static final int VELOCITY_DENY_COUNT = 15;
    public static final double ML_CHALLENGE_SCORE = 0.6;
    public static final double ML_DENY_SCORE = 0.9;

    private RiskTestData() {}

    public static AppProperties.Risk risk() {
        return new AppProperties.Risk(CHALLENGE_AMOUNT, DENY_AMOUNT, NEW_PAYEE_AMOUNT, FALLBACK_CHALLENGE_AMOUNT,
                VELOCITY_WINDOW, VELOCITY_CHALLENGE_COUNT, VELOCITY_DENY_COUNT, ML_CHALLENGE_SCORE, ML_DENY_SCORE);
    }

    public static AppProperties properties() {
        return TestProps.with(null, risk(), null);
    }

    public static AppProperties observeOnlyProperties() {
        return TestProps.with(null, risk(),
                new AppProperties.Antifraud("http", "http://localhost", Duration.ofMillis(100), true));
    }

    public static RiskRequest request(String amount) {
        return request(new BigDecimal(amount), "RUB");
    }

    public static RiskRequest request(BigDecimal amount, String currency) {
        return new RiskRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                amount, currency, AT);
    }
}
