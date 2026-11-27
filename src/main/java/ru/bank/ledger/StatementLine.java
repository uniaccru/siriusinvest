package ru.bank.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record StatementLine(UUID transferId, Direction direction, BigDecimal amount, BigDecimal balanceAfter, Instant at) {
    public static StatementLine from(LedgerEntry e) {
        return new StatementLine(e.getTransferId(), e.getDirection(), e.getAmount(), e.getBalanceAfter(), e.getCreatedAt());
    }
}
