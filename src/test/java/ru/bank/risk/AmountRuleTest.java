package ru.bank.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.bank.support.RiskTestData;

class AmountRuleTest {

    private final AmountRule rule = new AmountRule(RiskTestData.properties());

    private Optional<RuleHit> evaluate(String amount) {
        return rule.evaluate(RiskTestData.request(amount));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.01", "1", "99999.99", "99999.999"})
    void amountBelowChallengeThresholdIsNotFlagged(String amount) {
        assertThat(evaluate(amount)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"100000", "100000.00", "100000.01", "500000", "999999.99"})
    void amountFromChallengeThresholdUpToDenyThresholdRequiresConfirmation(String amount) {
        assertThat(evaluate(amount)).contains(new RuleHit(Decision.CHALLENGE, "AMOUNT_REQUIRES_CONFIRMATION"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1000000", "1000000.00", "1000000.01", "99999999.99"})
    void amountFromDenyThresholdIsDenied(String amount) {
        assertThat(evaluate(amount)).contains(new RuleHit(Decision.DENY, "AMOUNT_ABOVE_HARD_LIMIT"));
    }

    @Test
    void comparisonIgnoresScaleOfTheAmount() {
        assertThat(evaluate("100000")).isEqualTo(evaluate("100000.00"));
    }
}
