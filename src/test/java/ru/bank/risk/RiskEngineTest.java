package ru.bank.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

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
}
