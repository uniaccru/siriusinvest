package ru.bank.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.bank.support.TransferBuilder.aTransfer;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import ru.bank.account.Account;
import ru.bank.risk.Decision;
import ru.bank.risk.RiskResult;
import ru.bank.support.AccountBuilder;

class TransferTest {

    private static final Instant CREATED_AT = Instant.parse("2026-01-01T12:00:00Z");
    private static final Instant LATER = CREATED_AT.plus(Duration.ofMinutes(1));

    private Transfer transfer;

    @BeforeEach
    void setUp() {
        transfer = aTransfer().build();
    }

    private static Transfer inStatus(TransferStatus status) {
        return aTransfer().status(status).build();
    }

    @Test
    void newTransferCopiesAccountsAndAmountAndStartsAsCreated() {
        Account from = AccountBuilder.anAccount().build();
        Account to = AccountBuilder.anAccount().build();
        UUID initiator = UUID.randomUUID();

        Transfer created = Transfer.create("key-1", "hash-1", initiator, from, to, new BigDecimal("12.50"), "RUB", CREATED_AT);

        assertThat(created.getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(created.getIdempotencyKey()).isEqualTo("key-1");
        assertThat(created.getRequestHash()).isEqualTo("hash-1");
        assertThat(created.getInitiatorId()).isEqualTo(initiator);
        assertThat(created.getFromAccountId()).isEqualTo(from.getId());
        assertThat(created.getToAccountId()).isEqualTo(to.getId());
        assertThat(created.getFromAccountNumber()).isEqualTo(from.getNumber());
        assertThat(created.getToAccountNumber()).isEqualTo(to.getNumber());
        assertThat(created.getAmount()).isEqualByComparingTo("12.50");
        assertThat(created.getCurrency()).isEqualTo("RUB");
        assertThat(created.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(created.getUpdatedAt()).isEqualTo(CREATED_AT);
        assertThat(created.getCompletedAt()).isNull();
        assertThat(created.getOtpAttempts()).isZero();
    }

    @Test
    void appliedRiskIsStoredWithJoinedReasonsAndScore() {
        transfer.applyRisk(new RiskResult(Decision.CHALLENGE, List.of("A", "B"), 0.7, "model-1"));

        assertThat(transfer.getRiskDecision()).isEqualTo(Decision.CHALLENGE);
        assertThat(transfer.getRiskReasons()).isEqualTo("A,B");
        assertThat(transfer.getMlScore()).isEqualTo(0.7);
    }

    @Test
    void riskIsAppliedOnlyOnce() {
        transfer.applyRisk(new RiskResult(Decision.CHALLENGE, List.of("A"), 0.7, "model-1"));

        transfer.applyRisk(new RiskResult(Decision.DENY, List.of("B"), 0.99, "model-1"));

        assertThat(transfer.getRiskDecision()).isEqualTo(Decision.CHALLENGE);
        assertThat(transfer.getRiskReasons()).isEqualTo("A");
    }

    @Test
    void missingRiskIsIgnored() {
        transfer.applyRisk(null);

        assertThat(transfer.getRiskDecision()).isNull();
    }

    @Test
    void challengeStoresOtpDataAndResetsAttempts() {
        transfer.challenge("otp-hash", LATER.plus(Duration.ofMinutes(5)), LATER);

        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.CHALLENGED);
        assertThat(transfer.getOtpHash()).isEqualTo("otp-hash");
        assertThat(transfer.getOtpExpiresAt()).isEqualTo(LATER.plus(Duration.ofMinutes(5)));
        assertThat(transfer.getOtpAttempts()).isZero();
        assertThat(transfer.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void otpAttemptsAreCountedOneByOne() {
        transfer.challenge("otp-hash", LATER, CREATED_AT);

        assertThat(transfer.registerOtpAttempt()).isEqualTo(1);
        assertThat(transfer.registerOtpAttempt()).isEqualTo(2);
        assertThat(transfer.getOtpAttempts()).isEqualTo(2);
    }

    @Test
    void completeSetsCompletionTime() {
        transfer.complete(LATER);

        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(transfer.getCompletedAt()).isEqualTo(LATER);
        assertThat(transfer.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void rejectStoresTheReason() {
        transfer.reject("RISK_DENIED", LATER);

        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.REJECTED);
        assertThat(transfer.getFailureReason()).isEqualTo("RISK_DENIED");
    }

    @Test
    void failStoresTheReason() {
        transfer.fail("GATEWAY_DECLINED", LATER);

        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.FAILED);
        assertThat(transfer.getFailureReason()).isEqualTo("GATEWAY_DECLINED");
    }

    @Test
    void expireIsOnlyPossibleAfterAChallenge() {
        Transfer challenged = inStatus(TransferStatus.CHALLENGED);

        challenged.expire(LATER);

        assertThat(challenged.getStatus()).isEqualTo(TransferStatus.EXPIRED);
        assertThat(challenged.getFailureReason()).isEqualTo("OTP_EXPIRED");
    }

    @Test
    void createdTransferCannotExpire() {
        assertThatThrownBy(() -> transfer.expire(LATER))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Illegal transfer transition CREATED -> EXPIRED");
    }

    @Test
    void challengedTransferCannotBeChallengedAgain() {
        Transfer challenged = inStatus(TransferStatus.CHALLENGED);

        assertThatThrownBy(() -> challenged.challenge("hash", LATER, LATER))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void finishedTransferCannotBeCompleted(TransferStatus status) {
        Transfer finished = inStatus(status);

        assertThatThrownBy(() -> finished.complete(LATER)).isInstanceOf(IllegalStateException.class);
        assertThat(finished.getStatus()).isEqualTo(status);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void finishedTransferCannotBeRejected(TransferStatus status) {
        Transfer finished = inStatus(status);

        assertThatThrownBy(() -> finished.reject("X", LATER)).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void finishedTransferCannotFail(TransferStatus status) {
        Transfer finished = inStatus(status);

        assertThatThrownBy(() -> finished.fail("X", LATER)).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void finishedTransferCannotBeChallenged(TransferStatus status) {
        Transfer finished = inStatus(status);

        assertThatThrownBy(() -> finished.challenge("hash", LATER, LATER)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failedTransitionKeepsTheTransferUnchanged() {
        Transfer completed = inStatus(TransferStatus.COMPLETED);

        assertThatThrownBy(() -> completed.fail("X", LATER)).isInstanceOf(IllegalStateException.class);

        assertThat(completed.getStatus()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(completed.getFailureReason()).isNull();
    }
}
