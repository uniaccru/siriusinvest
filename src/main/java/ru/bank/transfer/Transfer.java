package ru.bank.transfer;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import ru.bank.account.Account;
import ru.bank.risk.Decision;
import ru.bank.risk.RiskResult;

@Entity
@Table(name = "transfers")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Transfer {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false, updatable = false)
    private String requestHash;

    @Column(name = "initiator_id", nullable = false, updatable = false)
    private UUID initiatorId;

    @Column(name = "from_account_id", nullable = false, updatable = false)
    private UUID fromAccountId;

    @Column(name = "to_account_id", nullable = false, updatable = false)
    private UUID toAccountId;

    @Column(name = "from_account_number", nullable = false, updatable = false)
    private String fromAccountNumber;

    @Column(name = "to_account_number", nullable = false, updatable = false)
    private String toAccountNumber;

    @Column(nullable = false, updatable = false)
    private BigDecimal amount;

    @Column(nullable = false, updatable = false)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TransferStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "risk_decision")
    private Decision riskDecision;

    @Column(name = "risk_reasons")
    private String riskReasons;

    @Column(name = "ml_score")
    private Double mlScore;

    @Column(name = "otp_hash")
    private String otpHash;

    @Column(name = "otp_expires_at")
    private Instant otpExpiresAt;

    @Column(name = "otp_attempts", nullable = false)
    private int otpAttempts;

    @Column(name = "failure_reason")
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    public static Transfer create(String idempotencyKey, String requestHash, UUID initiatorId,
                                  Account from, Account to, BigDecimal amount, String currency, Instant now) {
        Transfer t = new Transfer();
        t.idempotencyKey = idempotencyKey;
        t.requestHash = requestHash;
        t.initiatorId = initiatorId;
        t.fromAccountId = from.getId();
        t.toAccountId = to.getId();
        t.fromAccountNumber = from.getNumber();
        t.toAccountNumber = to.getNumber();
        t.amount = amount;
        t.currency = currency;
        t.status = TransferStatus.CREATED;
        t.createdAt = now;
        t.updatedAt = now;
        return t;
    }

    public void applyRisk(RiskResult risk) {
        if (risk == null || this.riskDecision != null) {
            return;
        }
        this.riskDecision = risk.decision();
        this.riskReasons = String.join(",", risk.reasons());
        this.mlScore = risk.mlScore();
    }

    public void challenge(String otpHash, Instant expiresAt, Instant now) {
        transition(TransferStatus.CHALLENGED, now);
        this.otpHash = otpHash;
        this.otpExpiresAt = expiresAt;
        this.otpAttempts = 0;
    }

    public int registerOtpAttempt() {
        return ++this.otpAttempts;
    }

    public void complete(Instant now) {
        transition(TransferStatus.COMPLETED, now);
        this.completedAt = now;
    }

    public void reject(String reason, Instant now) {
        transition(TransferStatus.REJECTED, now);
        this.failureReason = reason;
    }

    public void fail(String reason, Instant now) {
        transition(TransferStatus.FAILED, now);
        this.failureReason = reason;
    }

    public void expire(Instant now) {
        transition(TransferStatus.EXPIRED, now);
        this.failureReason = "OTP_EXPIRED";
    }

    private void transition(TransferStatus next, Instant now) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalStateException("Illegal transfer transition " + status + " -> " + next);
        }
        this.status = next;
        this.updatedAt = now;
    }
}
