package ru.bank.risk;

import java.util.Optional;
import org.springframework.stereotype.Component;
import ru.bank.config.AppProperties;

/** Частота исходящих переводов со счёта за окно времени. */
@Component
public class VelocityRule implements RiskRule {

    private final AppProperties.Risk cfg;
    private final ActivityProvider activity;

    public VelocityRule(AppProperties props, ActivityProvider activity) {
        this.cfg = props.risk();
        this.activity = activity;
    }

    @Override
    public Optional<RuleHit> evaluate(RiskRequest r) {
        long count = activity.recentOutgoingCount(
                r.fromAccountId(), r.at().minus(cfg.velocityWindow()), r.transferId());
        if (count >= cfg.velocityDenyCount()) {
            return Optional.of(new RuleHit(Decision.DENY, "VELOCITY_EXCEEDED"));
        }
        if (count >= cfg.velocityChallengeCount()) {
            return Optional.of(new RuleHit(Decision.CHALLENGE, "VELOCITY_HIGH"));
        }
        return Optional.empty();
    }
}
