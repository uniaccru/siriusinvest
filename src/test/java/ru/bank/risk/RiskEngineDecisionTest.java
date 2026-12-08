package ru.bank.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.bank.config.AppProperties;
import ru.bank.support.RiskTestData;

class RiskEngineDecisionTest {

    private static final String MODEL_VERSION = "model-1";

    private final ActivityProvider activity = mock(ActivityProvider.class);

    private AppProperties props;

    @BeforeEach
    void setUp() {
        props = RiskTestData.properties();
    }

    private RiskEngine engine(AntifraudClient client, RiskRule... rules) {
        return new RiskEngine(List.of(rules), client, activity, props);
    }

    private static AntifraudClient scoring(double score) {
        return request -> new AntifraudResponse(score, MODEL_VERSION);
    }

    private static AntifraudClient failing(RuntimeException error) {
        return request -> {
            throw error;
        };
    }

    private static RiskRule rule(Decision decision, String code) {
        return request -> Optional.of(new RuleHit(decision, code));
    }

    private static RiskRule silentRule() {
        return request -> Optional.empty();
    }

    static Stream<Arguments> scoresAndDecisions() {
        return Stream.of(
                Arguments.of(0.0, Decision.ALLOW),
                Arguments.of(0.59, Decision.ALLOW),
                Arguments.of(0.6, Decision.CHALLENGE),
                Arguments.of(0.89, Decision.CHALLENGE),
                Arguments.of(0.9, Decision.DENY),
                Arguments.of(1.0, Decision.DENY));
    }

    static Stream<Arguments> invalidModelResponses() {
        return Stream.of(
                Arguments.of("null response", (AntifraudClient) request -> null),
                Arguments.of("NaN score", (AntifraudClient) request -> new AntifraudResponse(Double.NaN, MODEL_VERSION)),
                Arguments.of("infinite score", (AntifraudClient) request -> new AntifraudResponse(Double.POSITIVE_INFINITY, MODEL_VERSION)),
                Arguments.of("negative score", (AntifraudClient) request -> new AntifraudResponse(-0.01, MODEL_VERSION)),
                Arguments.of("score above one", (AntifraudClient) request -> new AntifraudResponse(1.01, MODEL_VERSION)),
                Arguments.of("missing model version", (AntifraudClient) request -> new AntifraudResponse(0.1, null)),
                Arguments.of("blank model version", (AntifraudClient) request -> new AntifraudResponse(0.1, "  ")));
    }

    @ParameterizedTest
    @MethodSource("scoresAndDecisions")
    void modelScoreThresholdsDecideWhenNoRuleHits(double score, Decision expected) {
        RiskResult result = engine(scoring(score), silentRule()).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(expected);
        assertThat(result.mlScore()).isEqualTo(score);
        assertThat(result.modelVersion()).isEqualTo(MODEL_VERSION);
    }

    @Test
    void strictestDecisionAmongRulesAndModelWins() {
        RiskResult result = engine(scoring(0.95), rule(Decision.CHALLENGE, "RULE_A")).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(Decision.DENY);
    }

    @Test
    void ruleDenyIsNotOverriddenByLowModelScore() {
        RiskResult result = engine(scoring(0.01), rule(Decision.DENY, "RULE_A")).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(Decision.DENY);
    }

    @Test
    void ruleChallengeIsNotOverriddenByLowModelScore() {
        RiskResult result = engine(scoring(0.01), rule(Decision.CHALLENGE, "RULE_A")).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(Decision.CHALLENGE);
    }

    @Test
    void reasonsKeepRuleOrderAndEndWithTheModelReason() {
        RiskResult result = engine(scoring(0.7), rule(Decision.CHALLENGE, "RULE_A"), rule(Decision.CHALLENGE, "RULE_B"))
                .evaluate(RiskTestData.request("1000"));

        assertThat(result.reasons()).containsExactly("RULE_A", "RULE_B", "ML_SCORE_MEDIUM");
    }

    @Test
    void rulesThatDoNotHitAddNoReasons() {
        RiskResult result = engine(scoring(0.0), silentRule(), silentRule()).evaluate(RiskTestData.request("1000"));

        assertThat(result.reasons()).isEmpty();
    }

    @Test
    void resultReasonsCannotBeModified() {
        RiskResult result = engine(scoring(0.0), silentRule()).evaluate(RiskTestData.request("1000"));

        assertThatThrownBy(() -> result.reasons().add("X"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidModelResponses")
    void invalidModelResponseFallsBackToRules(String description, AntifraudClient client) {
        RiskResult result = engine(client, silentRule()).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(Decision.ALLOW);
        assertThat(result.reasons()).containsExactly("ML_UNAVAILABLE");
        assertThat(result.mlScore()).isNull();
        assertThat(result.modelVersion()).isNull();
    }

    @Test
    void modelFailureFallsBackToRules() {
        RiskResult result = engine(failing(new IllegalStateException("timeout")), silentRule())
                .evaluate(RiskTestData.request("1000"));

        assertThat(result.reasons()).containsExactly("ML_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.01", "49999.99"})
    void fallbackAllowsAmountsBelowTheStricterThreshold(String amount) {
        RiskResult result = engine(failing(new IllegalStateException("down")), silentRule())
                .evaluate(RiskTestData.request(amount));

        assertThat(result.decision()).isEqualTo(Decision.ALLOW);
    }

    @ParameterizedTest
    @ValueSource(strings = {"50000", "50000.00", "99999.99"})
    void fallbackChallengesAmountsFromTheStricterThreshold(String amount) {
        RiskResult result = engine(failing(new IllegalStateException("down")), silentRule())
                .evaluate(RiskTestData.request(amount));

        assertThat(result.decision()).isEqualTo(Decision.CHALLENGE);
        assertThat(result.reasons()).containsExactly("ML_UNAVAILABLE", "ML_UNAVAILABLE_HIGH_AMOUNT");
    }

    @Test
    void fallbackNeverLowersADenyFromRules() {
        RiskResult result = engine(failing(new IllegalStateException("down")), rule(Decision.DENY, "RULE_A"))
                .evaluate(RiskTestData.request("60000"));

        assertThat(result.decision()).isEqualTo(Decision.DENY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"USD", "EUR", "rub", ""})
    void unsupportedCurrencyFallsBackToRulesBecauseTheModelIsRubOnly(String currency) {
        RiskRequest request = RiskTestData.request(new BigDecimal("1000"), currency);

        RiskResult result = engine(scoring(0.99), silentRule()).evaluate(request);

        assertThat(result.reasons()).containsExactly("ML_UNAVAILABLE");
        assertThat(result.mlScore()).isNull();
    }

    @Test
    void observeOnlyModeNeverDeniesOrChallengesByModelScore() {
        props = RiskTestData.observeOnlyProperties();

        RiskResult result = engine(scoring(0.99), silentRule()).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(Decision.ALLOW);
        assertThat(result.reasons()).containsExactly("ML_OBSERVE_SUSPICIOUS");
    }

    @Test
    void observeOnlyModeDoesNotFlagScoresBelowTheChallengeThreshold() {
        props = RiskTestData.observeOnlyProperties();

        RiskResult result = engine(scoring(0.59), silentRule()).evaluate(RiskTestData.request("1000"));

        assertThat(result.reasons()).isEmpty();
    }

    @Test
    void observeOnlyModeStillAppliesRules() {
        props = RiskTestData.observeOnlyProperties();

        RiskResult result = engine(scoring(0.0), rule(Decision.DENY, "RULE_A")).evaluate(RiskTestData.request("1000"));

        assertThat(result.decision()).isEqualTo(Decision.DENY);
    }

    @Test
    void knownPairFlagIsPassedToTheModelAsOne() {
        RiskRequest request = RiskTestData.request("1000");
        when(activity.hasPreviousSuccess(request.fromAccountId(), request.toAccountId(), request.at())).thenReturn(true);
        int[] captured = new int[1];

        engine(features -> {
            captured[0] = features.hasPreviousSuccess();
            return new AntifraudResponse(0.0, MODEL_VERSION);
        }, silentRule()).evaluate(request);

        assertThat(captured[0]).isEqualTo(1);
    }

    @Test
    void unknownPairFlagIsPassedToTheModelAsZero() {
        int[] captured = new int[] {-1};

        engine(features -> {
            captured[0] = features.hasPreviousSuccess();
            return new AntifraudResponse(0.0, MODEL_VERSION);
        }, silentRule()).evaluate(RiskTestData.request("1000"));

        assertThat(captured[0]).isZero();
    }
}
