package ru.bank.transfer;

import java.math.BigDecimal;
import java.util.UUID;
import ru.bank.account.Account;

public record CreateTransferCommand(UUID userId, String idempotencyKey, Account from, Account to,
                                    BigDecimal amount, String currency) {}
