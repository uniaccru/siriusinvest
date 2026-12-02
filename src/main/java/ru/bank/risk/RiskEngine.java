package ru.bank.risk;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.bank.config.AppProperties;

/**
 * Единая точка принятия решения ALLOW / CHALLENGE / DENY.
 * Итог = самое строгое решение среди правил и антифрод-модели.
 * Модель только выдаёт score; пороги и итоговое решение остаются здесь (меняются конфигом).
 * Если модель недоступна, работают правила + более строгий порог суммы (fail-safe, а не fail-open).
 */
@Slf4j
@Service
public class RiskEngine {

    private final List<RiskRule> rules;
    private final AntifraudClient antifraud;
    private final ActivityProvider activity;
    private final AppProperties.Risk cfg;
    private final boolean observeOnly;

    public RiskEngine(List<RiskRule> rules, AntifraudClient antifraud, ActivityProvider activity, AppProperties props) {
        this.rules = rules;
        this.antifraud = antifraud;
        this.activity = activity;
        this.cfg = props.risk();
        this.observeOnly = props.antifraud() != null && props.antifraud().observeOnly();
    }

    public RiskResult evaluate(RiskRequest req) {
        Decision decision = Decision.ALLOW;
        List<String> reasons = new ArrayList<>();

        for (RiskRule rule : rules) {
            Optional<RuleHit> hit = rule.evaluate(req);
            if (hit.isPresent()) {
                decision = Decision.worst(decision, hit.get().decision());
                reasons.add(hit.get().code());
            }
        }

        Double score = null;
        String modelVersion = null;
        try {
            AntifraudResponse resp = antifraud.score(buildFeatures(req));
            if (resp == null || !Double.isFinite(resp.score()) || resp.score() < 0 || resp.score() > 1
                    || resp.modelVersion() == null || resp.modelVersion().isBlank()) {
                throw new IllegalStateException("Invalid antifraud response");
            }
            score = resp.score();
            modelVersion = resp.modelVersion();
            log.info("ML_SCORING transferId={} score={} modelVersion={} observeOnly={}",
                    req.transferId(), score, modelVersion, observeOnly);
            if (observeOnly) {
                if (score >= cfg.mlChallengeScore()) {
                    reasons.add("ML_OBSERVE_SUSPICIOUS");
                }
            } else if (score >= cfg.mlDenyScore()) {
                decision = Decision.worst(decision, Decision.DENY);
                reasons.add("ML_SCORE_HIGH");
            } else if (score >= cfg.mlChallengeScore()) {
                decision = Decision.worst(decision, Decision.CHALLENGE);
                reasons.add("ML_SCORE_MEDIUM");
            }
        } catch (Exception e) {
            // таймаут, открытый circuit breaker, 5xx и т.д.
            log.warn("Antifraud model unavailable, falling back to rules only: {}", e.toString());
            reasons.add("ML_UNAVAILABLE");
            if (req.amount().compareTo(cfg.fallbackChallengeAmount()) >= 0) {
                decision = Decision.worst(decision, Decision.CHALLENGE);
                reasons.add("ML_UNAVAILABLE_HIGH_AMOUNT");
            }
        }
        return new RiskResult(decision, List.copyOf(reasons), score, modelVersion);
    }

    private AntifraudRequest buildFeatures(RiskRequest req) {
        if (!"RUB".equals(req.currency())) {
            throw new IllegalArgumentException("Recipient model only supports RUB");
        }
        boolean known = activity.hasPreviousSuccess(req.fromAccountId(), req.toAccountId(), req.at());
        var utc = req.at().atZone(ZoneOffset.UTC);
        return new AntifraudRequest(req.amount(), utc.getHour(), utc.getDayOfWeek().getValue() - 1, known ? 1 : 0);
    }
}
