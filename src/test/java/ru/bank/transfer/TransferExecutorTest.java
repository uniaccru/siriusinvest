package ru.bank.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.bank.support.AccountBuilder.anAccount;
import static ru.bank.support.ErrorAssertions.assertBusinessRule;
import static ru.bank.support.ErrorAssertions.assertNotFound;
import static ru.bank.support.TransferBuilder.aTransfer;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import ru.bank.account.Account;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.common.BusinessRuleException;
import ru.bank.common.Masks;
import ru.bank.ledger.LedgerService;
import ru.bank.risk.Decision;
import ru.bank.risk.RiskResult;

class TransferExecutorTest {

    private static final Instant NOW = Instant.parse("2026-03-10T15:30:00Z");

    private final TransferRepository repo = mock(TransferRepository.class);
    private final LedgerService ledger = mock(LedgerService.class);
    private final AuditService audit = mock(AuditService.class);
    private final Account from = anAccount().build();
    private final Account to = anAccount().build();
    private final RiskResult risk = new RiskResult(Decision.ALLOW, List.of(), 0.05, "model-1");

    private TransferExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new TransferExecutor(repo, ledger, audit, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Transfer stored(TransferStatus status) {
        Transfer transfer = aTransfer().from(from).to(to).amount("250.00").status(status).build();
        when(repo.lockById(transfer.getId())).thenReturn(Optional.of(transfer));
        return transfer;
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"CREATED", "CHALLENGED"})
    void openTransferIsPostedToTheLedgerAndCompleted(TransferStatus status) {
        Transfer transfer = stored(status);

        Transfer result = executor.execute(transfer.getId(), risk);

        assertThat(result.getStatus()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(result.getCompletedAt()).isEqualTo(NOW);
        verify(ledger).post(transfer.getId(), from.getId(), to.getId(), transfer.getAmount(), "RUB");
    }

    @Test
    void completionIsAuditedWithMaskedAccountNumbers() {
        Transfer transfer = stored(TransferStatus.CREATED);

        executor.execute(transfer.getId(), risk);

        verify(audit).record(AuditEventType.TRANSFER_COMPLETED, transfer.getInitiatorId().toString(),
                transfer.getId().toString(), Map.<String, Object>of(
                        "from", Masks.account(from.getNumber()),
                        "to", Masks.account(to.getNumber()),
                        "amount", "250.00",
                        "currency", "RUB"));
    }

    @Test
    void riskResultIsStoredOnTheTransfer() {
        Transfer transfer = stored(TransferStatus.CREATED);

        executor.execute(transfer.getId(), risk);

        assertThat(transfer.getRiskDecision()).isEqualTo(Decision.ALLOW);
        assertThat(transfer.getMlScore()).isEqualTo(0.05);
    }

    @Test
    void executionWithoutRiskResultLeavesRiskFieldsEmpty() {
        Transfer transfer = stored(TransferStatus.CHALLENGED);

        executor.execute(transfer.getId(), null);

        assertThat(transfer.getRiskDecision()).isNull();
        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.COMPLETED);
    }

    @Test
    void completedTransferIsReturnedWithoutPostingAgain() {
        Transfer transfer = stored(TransferStatus.COMPLETED);

        Transfer result = executor.execute(transfer.getId(), risk);

        assertThat(result).isSameAs(transfer);
        verifyNoInteractions(ledger, audit);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"REJECTED", "FAILED", "EXPIRED"})
    void rejectedFailedOrExpiredTransferCannotBeExecuted(TransferStatus status) {
        Transfer transfer = stored(status);

        assertBusinessRule(() -> executor.execute(transfer.getId(), risk), "TRANSFER_NOT_EXECUTABLE");

        assertThat(transfer.getStatus()).isEqualTo(status);
        verifyNoInteractions(ledger, audit);
    }

    @Test
    void unknownTransferCannotBeExecuted() {
        when(repo.lockById(any())).thenReturn(Optional.empty());

        assertNotFound(() -> executor.execute(UUID.randomUUID(), risk), "TRANSFER_NOT_FOUND");
    }

    @Test
    void ledgerRejectionPropagatesAndLeavesTheTransferOpen() {
        Transfer transfer = stored(TransferStatus.CREATED);
        doThrow(new BusinessRuleException("INSUFFICIENT_FUNDS", "Insufficient funds"))
                .when(ledger).post(eq(transfer.getId()), any(), any(), any(), any());

        assertBusinessRule(() -> executor.execute(transfer.getId(), risk), "INSUFFICIENT_FUNDS");

        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.CREATED);
        verifyNoInteractions(audit);
    }

    @Test
    void unexpectedLedgerErrorPropagatesUnchanged() {
        Transfer transfer = stored(TransferStatus.CREATED);
        IllegalStateException failure = new IllegalStateException("database down");
        doThrow(failure).when(ledger).post(any(), any(), any(), any(), any());

        assertThatThrownBy(() -> executor.execute(transfer.getId(), risk)).isSameAs(failure);
    }
}
