package ru.bank.risk;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Заглушка до готовности ML-сервиса: score растёт с суммой. Включена при app.antifraud.mode=stub. */
@Component
@ConditionalOnProperty(prefix = "app.antifraud", name = "mode", havingValue = "stub", matchIfMissing = true)
public class StubAntifraudClient implements AntifraudClient {

    @Override
    public AntifraudResponse score(AntifraudRequest request) {
        double score = Math.min(0.99, request.amountNumeric().doubleValue() / 2_000_000.0);
        return new AntifraudResponse(score, "stub-0");
    }
}
