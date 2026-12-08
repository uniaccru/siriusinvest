package ru.bank.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.bank.support.RiskTestData;

class VelocityRuleTest {

    private final ActivityProvider activity = mock(ActivityProvider.class);
    private final RiskRequest request = RiskTestData.request("1000");

    private VelocityRule rule;

    @BeforeEach
    void setUp() {
        rule = new VelocityRule(RiskTestData.properties(), activity);
    }

    private Optional<RuleHit> evaluateWithRecentTransfers(long count) {
        when(activity.recentOutgoingCount(request.fromAccountId(), windowStart(), request.transferId())).thenReturn(count);
        return rule.evaluate(request);
    }

    private Instant windowStart() {
        return request.at().minus(RiskTestData.VELOCITY_WINDOW);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 4})
    void fewRecentTransfersAreNotFlagged(long count) {
        assertThat(evaluateWithRecentTransfers(count)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {5, 6, 14})
    void manyRecentTransfersRequireConfirmation(long count) {
        assertThat(evaluateWithRecentTransfers(count)).contains(new RuleHit(Decision.CHALLENGE, "VELOCITY_HIGH"));
    }

    @ParameterizedTest
    @ValueSource(longs = {15, 16, 1000})
    void excessiveRecentTransfersAreDenied(long count) {
        assertThat(evaluateWithRecentTransfers(count)).contains(new RuleHit(Decision.DENY, "VELOCITY_EXCEEDED"));
    }

    @Test
    void countsOutgoingTransfersOfTheSourceAccountInsideTheWindowExcludingTheCurrentOne() {
        evaluateWithRecentTransfers(0);

        verify(activity).recentOutgoingCount(request.fromAccountId(), windowStart(), request.transferId());
    }
}
