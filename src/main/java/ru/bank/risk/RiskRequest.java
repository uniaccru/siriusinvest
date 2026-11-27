package ru.bank.risk;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record RiskRequest(UUID transferId, UUID initiatorId, UUID fromAccountId, UUID toAccountId,
                          BigDecimal amount, String currency, Instant at) {}
