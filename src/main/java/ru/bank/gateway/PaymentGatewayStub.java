package ru.bank.gateway;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Заглушка платёжного шлюза. Одобряет всё, кроме суммы 666.00 (для проверки сценария отказа). */
@Component
public class PaymentGatewayStub implements PaymentGateway {

    private static final BigDecimal DECLINE_AMOUNT = new BigDecimal("666.00");

    @Override
    public GatewayResult authorize(UUID transferId, BigDecimal amount, String currency) {
        if (amount.compareTo(DECLINE_AMOUNT) == 0) {
            return new GatewayResult(false, null, "STUB_DECLINED");
        }
        return new GatewayResult(true, "STUB-" + transferId, null);
    }
}
