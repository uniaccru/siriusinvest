package ru.bank.transfer;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Клиентское представление. Намеренно без risk_decision/reasons/score: не раскрываем логику антифрода. */
public record TransferView(UUID id, TransferStatus status, String fromAccount, String toAccount,
                           BigDecimal amount, String currency, String failureReason,
                           Instant createdAt, Instant completedAt) {

    public static TransferView from(Transfer t) {
        return new TransferView(t.getId(), t.getStatus(), t.getFromAccountNumber(), t.getToAccountNumber(),
                t.getAmount(), t.getCurrency(), t.getFailureReason(), t.getCreatedAt(), t.getCompletedAt());
    }
}
