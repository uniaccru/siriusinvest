package ru.bank.risk;

import java.util.Optional;
import org.springframework.stereotype.Component;
import ru.bank.config.AppProperties;

/** Крупная сумма новому получателю требует подтверждения. */
@Component
public class NewPayeeRule implements RiskRule {

    private final AppProperties.Risk cfg;
    private final ActivityProvider activity;

    public NewPayeeRule(AppProperties props, ActivityProvider activity) {
        this.cfg = props.risk();
        this.activity = activity;
    }

    @Override
    public Optional<RuleHit> evaluate(RiskRequest r) {
        if (r.amount().compareTo(cfg.newPayeeAmount()) >= 0
                && !activity.isKnownPayee(r.initiatorId(), r.toAccountId())) {
            return Optional.of(new RuleHit(Decision.CHALLENGE, "NEW_PAYEE_LARGE_AMOUNT"));
        }
        return Optional.empty();
    }
}
