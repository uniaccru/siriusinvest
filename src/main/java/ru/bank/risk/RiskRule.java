package ru.bank.risk;

import java.util.Optional;

/** Детерминированное правило. Новые правила добавляются как @Component, движок подхватывает их сам. */
public interface RiskRule {
    Optional<RuleHit> evaluate(RiskRequest request);
}
