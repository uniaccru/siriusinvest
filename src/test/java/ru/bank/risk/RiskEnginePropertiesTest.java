package ru.bank.risk;

import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.BigRange;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.Scale;
import ru.bank.config.AppProperties;
import ru.bank.support.RiskTestData;

class RiskEnginePropertiesTest {

    private static final String MODEL_VERSION = "model-1";

    private final AppProperties props = RiskTestData.properties();
    private final ActivityProvider activity = mock(ActivityProvider.class);

    private RiskEngine engineScoring(double score) {
        return new RiskEngine(List.of(new AmountRule(props)),
                request -> new AntifraudResponse(score, MODEL_VERSION), activity, props);
    }

    private RiskEngine engineWithUnavailableModel() {
        AntifraudClient down = request -> {
            throw new IllegalStateException("unavailable");
        };
        return new RiskEngine(List.of(new AmountRule(props)), down, activity, props);
    }

    private Decision decide(RiskEngine engine, BigDecimal amount) {
        return engine.evaluate(RiskTestData.request(amount, "RUB")).decision();
    }

    @Property
    boolean largerAmountNeverLowersTheDecision(
            @ForAll @BigRange(min = "0.01", max = "3000000") @Scale(2) BigDecimal first,
            @ForAll @BigRange(min = "0.01", max = "3000000") @Scale(2) BigDecimal second,
            @ForAll @DoubleRange(min = 0.0, max = 1.0) double score) {
        RiskEngine engine = engineScoring(score);
        BigDecimal smaller = first.min(second);
        BigDecimal larger = first.max(second);

        return decide(engine, smaller).ordinal() <= decide(engine, larger).ordinal();
    }

    @Property
    boolean higherModelScoreNeverLowersTheDecision(
            @ForAll @BigRange(min = "0.01", max = "3000000") @Scale(2) BigDecimal amount,
            @ForAll @DoubleRange(min = 0.0, max = 1.0) double first,
            @ForAll @DoubleRange(min = 0.0, max = 1.0) double second) {
        double lower = Math.min(first, second);
        double higher = Math.max(first, second);

        return decide(engineScoring(lower), amount).ordinal() <= decide(engineScoring(higher), amount).ordinal();
    }

    @Property
    boolean decisionIsNeverMoreLenientThanTheAmountRule(
            @ForAll @BigRange(min = "0.01", max = "3000000") @Scale(2) BigDecimal amount,
            @ForAll @DoubleRange(min = 0.0, max = 1.0) double score) {
        Decision byAmount = new AmountRule(props).evaluate(RiskTestData.request(amount, "RUB"))
                .map(RuleHit::decision).orElse(Decision.ALLOW);

        return decide(engineScoring(score), amount).ordinal() >= byAmount.ordinal();
    }

    @Property
    boolean unavailableModelNeverMakesTheDecisionMoreLenient(
            @ForAll @BigRange(min = "0.01", max = "3000000") @Scale(2) BigDecimal amount) {
        Decision withModel = decide(engineScoring(0.0), amount);

        return decide(engineWithUnavailableModel(), amount).ordinal() >= withModel.ordinal();
    }
}
