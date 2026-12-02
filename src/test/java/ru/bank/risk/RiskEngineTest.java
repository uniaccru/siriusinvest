package ru.bank.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.bank.config.AppProperties;

class RiskEngineTest {

    private final AppProperties props = new AppProperties(null, null,
            new AppProperties.Risk(new BigDecimal("100000"), new BigDecimal("1000000"), new BigDecimal("30000"),
                    new BigDecimal("50000"), Duration.ofMinutes(10), 5, 15, 0.6, 0.9),
            null, null, null);
    private final ActivityProvider activity = mock(ActivityProvider.class);

    private RiskRequest request(String amount) {
        return new RiskRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal(amount), "RUB", Instant.parse("2026-01-01T12:00:00Z"));
    }

    private RiskEngine engine(AntifraudClient client) {
        return new RiskEngine(List.of(new AmountRule(props)), client, activity, props);
    }

    @Test
    void smallAmountWithLowScoreIsAllowed() {
        RiskResult r = engine(req -> new AntifraudResponse(0.05, "t-1")).evaluate(request("1000"));
        assertEquals(Decision.ALLOW, r.decision());
        assertEquals(0.05, r.mlScore());
    }

    @Test
    void largeAmountRequiresChallenge() {
        RiskResult r = engine(req -> new AntifraudResponse(0.05, "t-1")).evaluate(request("150000"));
        assertEquals(Decision.CHALLENGE, r.decision());
        assertTrue(r.reasons().contains("AMOUNT_REQUIRES_CONFIRMATION"));
    }

    @Test
    void hugeAmountIsDenied() {
        RiskResult r = engine(req -> new AntifraudResponse(0.05, "t-1")).evaluate(request("2000000"));
        assertEquals(Decision.DENY, r.decision());
    }

    @Test
    void highModelScoreDeniesEvenSmallAmount() {
        RiskResult r = engine(req -> new AntifraudResponse(0.95, "t-1")).evaluate(request("1000"));
        assertEquals(Decision.DENY, r.decision());
        assertTrue(r.reasons().contains("ML_SCORE_HIGH"));
    }

    @Test
    void modelOutageFallsBackToRulesAndStricterThreshold() {
        AntifraudClient down = req -> { throw new IllegalStateException("timeout"); };

        RiskResult small = engine(down).evaluate(request("1000"));
        assertEquals(Decision.ALLOW, small.decision());
        assertTrue(small.reasons().contains("ML_UNAVAILABLE"));
        assertNull(small.mlScore());

        RiskResult medium = engine(down).evaluate(request("60000"));
        assertEquals(Decision.CHALLENGE, medium.decision());
        assertTrue(medium.reasons().contains("ML_UNAVAILABLE_HIGH_AMOUNT"));
    }

    @Test
    void v2FeaturesUseUtcAndCompletedHistoryOfExactPair() {
        RiskRequest req = new RiskRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), new BigDecimal("5000"), "RUB", Instant.parse("2026-11-30T14:00:00Z"));
        when(activity.hasPreviousSuccess(req.fromAccountId(), req.toAccountId(), req.at())).thenReturn(true);
        engine(features -> {
            assertEquals(new BigDecimal("5000"), features.amountNumeric());
            assertEquals(14, features.hour());
            assertEquals(0, features.dayOfWeek());
            assertEquals(1, features.hasPreviousSuccess());
            return new AntifraudResponse(0.03, "catboost-recipient-v1");
        }).evaluate(req);
    }

    @Test
    void observationKeepsRulesAndRecordsSuspiciousScore() {
        AppProperties observed = new AppProperties(null, null, props.risk(),
                new AppProperties.Antifraud("http", "http://localhost", Duration.ofMillis(100), true),
                null, null);
        RiskEngine engine = new RiskEngine(List.of(new AmountRule(observed)),
                req -> new AntifraudResponse(0.95, "catboost-recipient-v1"), activity, observed);
        RiskResult result = engine.evaluate(request("1000"));
        assertEquals(Decision.ALLOW, result.decision());
        assertEquals(0.95, result.mlScore());
        assertTrue(result.reasons().contains("ML_OBSERVE_SUSPICIOUS"));
    }

    @Test
    void invalidScoreUsesFallback() {
        RiskResult result = engine(req -> new AntifraudResponse(Double.NaN, "t-1"))
                .evaluate(request("60000"));
        assertEquals(Decision.CHALLENGE, result.decision());
        assertTrue(result.reasons().contains("ML_UNAVAILABLE"));
        assertNull(result.mlScore());
    }
}
