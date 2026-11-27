package ru.bank.gateway;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Порт во внешнюю платёжную систему (СБП / Мир). transferId служит ключом идемпотентности на стороне шлюза.
 * Вызывается ВНЕ транзакции БД: нельзя держать блокировки счетов на время сетевого вызова.
 */
public interface PaymentGateway {
    GatewayResult authorize(UUID transferId, BigDecimal amount, String currency);
}
