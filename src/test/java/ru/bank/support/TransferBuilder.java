package ru.bank.support;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.test.util.ReflectionTestUtils;
import ru.bank.account.Account;
import ru.bank.transfer.Transfer;
import ru.bank.transfer.TransferStatus;

public final class TransferBuilder {

    public static final Instant CREATED_AT = Instant.parse("2026-01-01T12:00:00Z");

    private UUID id = UUID.randomUUID();
    private Account from = AccountBuilder.anAccount().build();
    private Account to = AccountBuilder.anAccount().build();
    private UUID initiatorId = from.getOwnerId();
    private String idempotencyKey = "key-" + UUID.randomUUID();
    private String requestHash = "request-hash";
    private BigDecimal amount = new BigDecimal("100.00");
    private String currency = "RUB";
    private TransferStatus status = TransferStatus.CREATED;
    private Instant createdAt = CREATED_AT;

    private TransferBuilder() {}

    public static TransferBuilder aTransfer() {
        return new TransferBuilder();
    }

    public TransferBuilder id(UUID id) {
        this.id = id;
        return this;
    }

    public TransferBuilder from(Account from) {
        this.from = from;
        this.initiatorId = from.getOwnerId();
        return this;
    }

    public TransferBuilder to(Account to) {
        this.to = to;
        return this;
    }

    public TransferBuilder initiator(UUID initiatorId) {
        this.initiatorId = initiatorId;
        return this;
    }

    public TransferBuilder amount(String amount) {
        this.amount = new BigDecimal(amount);
        return this;
    }

    public TransferBuilder currency(String currency) {
        this.currency = currency;
        return this;
    }

    public TransferBuilder status(TransferStatus status) {
        this.status = status;
        return this;
    }

    public TransferBuilder createdAt(Instant createdAt) {
        this.createdAt = createdAt;
        return this;
    }

    public Transfer build() {
        Transfer transfer = Transfer.create(idempotencyKey, requestHash, initiatorId, from, to, amount, currency, createdAt);
        ReflectionTestUtils.setField(transfer, "id", id);
        ReflectionTestUtils.setField(transfer, "status", status);
        return transfer;
    }
}
