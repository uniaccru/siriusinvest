package ru.bank.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.bank.support.RiskTestData;

class NewPayeeRuleTest {

    private final ActivityProvider activity = mock(ActivityProvider.class);

    private NewPayeeRule rule;

    @BeforeEach
    void setUp() {
        rule = new NewPayeeRule(RiskTestData.properties(), activity);
    }

    private void givenPayeeIsKnown(RiskRequest request, boolean known) {
        when(activity.isKnownPayee(request.initiatorId(), request.toAccountId())).thenReturn(known);
    }

    @ParameterizedTest
    @ValueSource(strings = {"30000", "30000.00", "30000.01", "99999.99"})
    void largeAmountToUnknownPayeeRequiresConfirmation(String amount) {
        RiskRequest request = RiskTestData.request(amount);
        givenPayeeIsKnown(request, false);

        assertThat(rule.evaluate(request)).contains(new RuleHit(Decision.CHALLENGE, "NEW_PAYEE_LARGE_AMOUNT"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"30000", "99999.99", "5000000"})
    void largeAmountToKnownPayeeIsNotFlagged(String amount) {
        RiskRequest request = RiskTestData.request(amount);
        givenPayeeIsKnown(request, true);

        assertThat(rule.evaluate(request)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.01", "100", "29999.99"})
    void smallAmountToUnknownPayeeIsNotFlagged(String amount) {
        RiskRequest request = RiskTestData.request(amount);
        givenPayeeIsKnown(request, false);

        assertThat(rule.evaluate(request)).isEmpty();
    }

    @Test
    void historyIsNotQueriedForSmallAmounts() {
        rule.evaluate(RiskTestData.request("100"));

        verifyNoInteractions(activity);
    }

    @Test
    void historyIsQueriedForTheInitiatorAndTheDestinationAccount() {
        RiskRequest request = RiskTestData.request("30000");
        givenPayeeIsKnown(request, true);

        Optional<RuleHit> hit = rule.evaluate(request);

        assertThat(hit).isEmpty();
        verify(activity).isKnownPayee(request.initiatorId(), request.toAccountId());
    }
}
