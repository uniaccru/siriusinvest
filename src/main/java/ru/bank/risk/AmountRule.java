package ru.bank.risk;

import java.util.Optional;
import org.springframework.stereotype.Component;
import ru.bank.config.AppProperties;

@Component
public class AmountRule implements RiskRule {

    private final AppProperties.Risk cfg;

    public AmountRule(AppProperties props) {
        this.cfg = props.risk();
    }

    @Override
    public Optional<RuleHit> evaluate(RiskRequest r) {
        if (r.amount().compareTo(cfg.denyAmount()) >= 0) {
            return Optional.of(new RuleHit(Decision.DENY, "AMOUNT_ABOVE_HARD_LIMIT"));
        }
        if (r.amount().compareTo(cfg.challengeAmount()) >= 0) {
            return Optional.of(new RuleHit(Decision.CHALLENGE, "AMOUNT_REQUIRES_CONFIRMATION"));
        }
        return Optional.empty();
    }
}
