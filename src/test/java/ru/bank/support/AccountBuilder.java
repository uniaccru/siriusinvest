package ru.bank.support;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.util.ReflectionTestUtils;
import ru.bank.account.Account;
import ru.bank.account.AccountStatus;
import ru.bank.account.AccountType;

public final class AccountBuilder {

    private static final AtomicLong SEQUENCE = new AtomicLong(40_817_810_000_000_000L);
    private static final Instant CREATED_AT = Instant.parse("2025-01-01T00:00:00Z");

    private UUID id = UUID.randomUUID();
    private UUID ownerId = UUID.randomUUID();
    private String number = Long.toString(SEQUENCE.incrementAndGet());
    private AccountType type = AccountType.CUSTOMER;
    private String currency = "RUB";
    private BigDecimal balance = new BigDecimal("0.00");
    private BigDecimal perTransferLimit = new BigDecimal("1000000.00");
    private BigDecimal dailyLimit = new BigDecimal("5000000.00");
    private AccountStatus status = AccountStatus.ACTIVE;

    private AccountBuilder() {}

    public static AccountBuilder anAccount() {
        return new AccountBuilder();
    }

    public AccountBuilder id(UUID id) {
        this.id = id;
        return this;
    }

    public AccountBuilder owner(UUID ownerId) {
        this.ownerId = ownerId;
        return this;
    }

    public AccountBuilder type(AccountType type) {
        this.type = type;
        return this;
    }

    public AccountBuilder currency(String currency) {
        this.currency = currency;
        return this;
    }

    public AccountBuilder balance(String balance) {
        this.balance = new BigDecimal(balance);
        return this;
    }

    public AccountBuilder perTransferLimit(String limit) {
        this.perTransferLimit = new BigDecimal(limit);
        return this;
    }

    public AccountBuilder dailyLimit(String limit) {
        this.dailyLimit = new BigDecimal(limit);
        return this;
    }

    public AccountBuilder status(AccountStatus status) {
        this.status = status;
        return this;
    }

    public Account build() {
        Account account = new Account(number, ownerId, type, currency, perTransferLimit, dailyLimit, CREATED_AT);
        account.credit(balance);
        ReflectionTestUtils.setField(account, "id", id);
        ReflectionTestUtils.setField(account, "status", status);
        return account;
    }
}
