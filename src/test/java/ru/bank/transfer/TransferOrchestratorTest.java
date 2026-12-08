package ru.bank.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.bank.support.AccountBuilder.anAccount;
import static ru.bank.support.ErrorAssertions.assertApiError;
import static ru.bank.support.ErrorAssertions.assertBusinessRule;
import static ru.bank.support.ErrorAssertions.assertNotFound;
import static ru.bank.support.TransferBuilder.aTransfer;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.account.AccountStatus;
import ru.bank.common.BusinessRuleException;
import ru.bank.common.NotFoundException;
import ru.bank.gateway.GatewayResult;
import ru.bank.gateway.PaymentGateway;
import ru.bank.risk.Decision;
import ru.bank.risk.RiskEngine;
import ru.bank.risk.RiskRequest;
import ru.bank.risk.RiskResult;

class TransferOrchestratorTest {

    private static final String KEY = "idempotency-key-1";
    private static final GatewayResult APPROVED = new GatewayResult(true, "ref-1", null);
    private static final GatewayResult DECLINED = new GatewayResult(false, null, "DECLINED");

    private final AccountService accounts = mock(AccountService.class);
    private final TransferRegistry registry = mock(TransferRegistry.class);
    private final TransferExecutor executor = mock(TransferExecutor.class);
    private final RiskEngine riskEngine = mock(RiskEngine.class);
    private final PaymentGateway gateway = mock(PaymentGateway.class);
    private final OtpSender otpSender = mock(OtpSender.class);
    private final TransferRepository transfers = mock(TransferRepository.class);
    private final UUID userId = UUID.randomUUID();
    private final Account from = anAccount().owner(userId).balance("1000.00").build();
    private final Account to = anAccount().build();

    private TransferOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        orchestrator = new TransferOrchestrator(accounts, registry, executor, riskEngine, gateway, otpSender,
                transfers, Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC));
        when(accounts.requireOwned(from.getNumber(), userId)).thenReturn(from);
        when(accounts.getByNumber(to.getNumber())).thenReturn(to);
    }

    private CreateTransferRequest request(String amount, String currency) {
        return new CreateTransferRequest(from.getNumber(), to.getNumber(), new BigDecimal(amount), currency);
    }

    private CreateTransferRequest request() {
        return request("150.00", null);
    }

    private Transfer transfer(TransferStatus status) {
        return aTransfer().from(from).to(to).amount("150.00").status(status).build();
    }

    private Transfer sameTransferIn(Transfer base, TransferStatus status) {
        return aTransfer().id(base.getId()).from(from).to(to).amount("150.00").status(status).build();
    }

    private RiskResult risk(Decision decision) {
        return new RiskResult(decision, List.of("REASON"), 0.1, "model-1");
    }

    private void givenCreated(Transfer transfer, boolean isNew) {
        when(registry.createOrGet(any())).thenReturn(new TransferRegistry.Created(transfer, isNew));
    }

    private void givenRisk(Decision decision) {
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk(decision));
    }

    private void givenGateway(Transfer transfer, GatewayResult result) {
        when(gateway.authorize(transfer.getId(), transfer.getAmount(), transfer.getCurrency())).thenReturn(result);
    }

    private void assertNothingWasPersisted() {
        verifyNoInteractions(registry, executor, riskEngine, gateway, otpSender);
    }

    @Test
    void allowedTransferIsCreatedScoredAuthorizedAndExecutedInThatOrder() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        givenRisk(Decision.ALLOW);
        givenGateway(created, APPROVED);
        when(executor.execute(eq(created.getId()), any())).thenReturn(sameTransferIn(created, TransferStatus.COMPLETED));

        TransferResult result = orchestrator.create(userId, KEY, request());

        InOrder order = inOrder(registry, riskEngine, gateway, executor);
        order.verify(registry).createOrGet(any());
        order.verify(riskEngine).evaluate(any(RiskRequest.class));
        order.verify(gateway).authorize(created.getId(), created.getAmount(), "RUB");
        order.verify(executor).execute(eq(created.getId()), any());
        assertThat(result.created()).isTrue();
        assertThat(result.view().status()).isEqualTo(TransferStatus.COMPLETED);
    }

    @Test
    void riskIsEvaluatedForTheStoredTransfer() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        givenRisk(Decision.DENY);
        when(registry.reject(any(), any())).thenReturn(sameTransferIn(created, TransferStatus.REJECTED));

        orchestrator.create(userId, KEY, request());

        ArgumentCaptor<RiskRequest> captor = ArgumentCaptor.forClass(RiskRequest.class);
        verify(riskEngine).evaluate(captor.capture());
        assertThat(captor.getValue()).isEqualTo(new RiskRequest(created.getId(), userId, from.getId(), to.getId(),
                created.getAmount(), "RUB", created.getCreatedAt()));
    }

    @Test
    void executorReceivesTheRiskResult() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        RiskResult risk = risk(Decision.ALLOW);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        givenGateway(created, APPROVED);
        when(executor.execute(created.getId(), risk)).thenReturn(sameTransferIn(created, TransferStatus.COMPLETED));

        orchestrator.create(userId, KEY, request());

        verify(executor).execute(created.getId(), risk);
    }

    @Test
    void deniedTransferIsRejectedWithoutCallingGatewayOrExecutor() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        RiskResult risk = risk(Decision.DENY);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        when(registry.reject(created.getId(), risk)).thenReturn(sameTransferIn(created, TransferStatus.REJECTED));

        TransferResult result = orchestrator.create(userId, KEY, request());

        assertThat(result.view().status()).isEqualTo(TransferStatus.REJECTED);
        verifyNoInteractions(gateway, executor, otpSender);
    }

    @Test
    void challengedTransferSendsTheOtpAndSkipsTheGateway() {
        Transfer created = transfer(TransferStatus.CREATED);
        Transfer challenged = sameTransferIn(created, TransferStatus.CHALLENGED);
        givenCreated(created, true);
        RiskResult risk = risk(Decision.CHALLENGE);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        when(registry.challenge(created.getId(), risk)).thenReturn(new TransferRegistry.ChallengeResult(challenged, "123456"));

        TransferResult result = orchestrator.create(userId, KEY, request());

        verify(otpSender).send(challenged, "123456");
        assertThat(result.view().status()).isEqualTo(TransferStatus.CHALLENGED);
        verifyNoInteractions(gateway, executor);
    }

    @Test
    void challengeWithoutNewCodeDoesNotSendAnotherOtp() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        RiskResult risk = risk(Decision.CHALLENGE);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        when(registry.challenge(created.getId(), risk))
                .thenReturn(new TransferRegistry.ChallengeResult(sameTransferIn(created, TransferStatus.CHALLENGED), null));

        orchestrator.create(userId, KEY, request());

        verifyNoInteractions(otpSender);
    }

    @Test
    void declinedByGatewayFailsTheTransferWithoutExecuting() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        RiskResult risk = risk(Decision.ALLOW);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        givenGateway(created, DECLINED);
        when(registry.fail(created.getId(), "GATEWAY_DECLINED", risk)).thenReturn(sameTransferIn(created, TransferStatus.FAILED));

        TransferResult result = orchestrator.create(userId, KEY, request());

        assertThat(result.view().status()).isEqualTo(TransferStatus.FAILED);
        verifyNoInteractions(executor);
    }

    @Test
    void businessErrorFromExecutionFailsTheTransferWithItsCode() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, true);
        RiskResult risk = risk(Decision.ALLOW);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        givenGateway(created, APPROVED);
        when(executor.execute(created.getId(), risk)).thenThrow(new BusinessRuleException("INSUFFICIENT_FUNDS", "x"));
        when(registry.fail(created.getId(), "INSUFFICIENT_FUNDS", risk)).thenReturn(sameTransferIn(created, TransferStatus.FAILED));

        TransferResult result = orchestrator.create(userId, KEY, request());

        assertThat(result.view().status()).isEqualTo(TransferStatus.FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"CHALLENGED", "COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void replayOfAnAlreadyProcessedRequestIsReturnedWithoutProcessingAgain(TransferStatus status) {
        givenCreated(transfer(status), false);

        TransferResult result = orchestrator.create(userId, KEY, request());

        assertThat(result.created()).isFalse();
        assertThat(result.view().status()).isEqualTo(status);
        verifyNoInteractions(riskEngine, gateway, executor, otpSender);
    }

    @Test
    void replayOfAnUnfinishedRequestResumesProcessing() {
        Transfer created = transfer(TransferStatus.CREATED);
        givenCreated(created, false);
        RiskResult risk = risk(Decision.DENY);
        when(riskEngine.evaluate(any(RiskRequest.class))).thenReturn(risk);
        when(registry.reject(created.getId(), risk)).thenReturn(sameTransferIn(created, TransferStatus.REJECTED));

        TransferResult result = orchestrator.create(userId, KEY, request());

        assertThat(result.created()).isFalse();
        assertThat(result.view().status()).isEqualTo(TransferStatus.REJECTED);
    }

    @Test
    void losingTheIdempotencyRaceReturnsTheWinnersTransfer() {
        Transfer existing = transfer(TransferStatus.COMPLETED);
        when(registry.createOrGet(any())).thenThrow(new DataIntegrityViolationException("duplicate key"));
        when(registry.getExisting(any())).thenReturn(existing);

        TransferResult result = orchestrator.create(userId, KEY, request());

        assertThat(result.created()).isFalse();
        assertThat(result.view().id()).isEqualTo(existing.getId());
        verifyNoInteractions(riskEngine, gateway, executor);
    }

    @Test
    void commandCarriesTheUserKeyAccountsAndAmountWithTwoDecimals() {
        givenCreated(transfer(TransferStatus.COMPLETED), true);

        orchestrator.create(userId, KEY, request("10", null));

        ArgumentCaptor<CreateTransferCommand> captor = ArgumentCaptor.forClass(CreateTransferCommand.class);
        verify(registry).createOrGet(captor.capture());
        CreateTransferCommand command = captor.getValue();
        assertThat(command.userId()).isEqualTo(userId);
        assertThat(command.idempotencyKey()).isEqualTo(KEY);
        assertThat(command.from()).isSameAs(from);
        assertThat(command.to()).isSameAs(to);
        assertThat(command.amount()).isEqualTo(new BigDecimal("10.00"));
        assertThat(command.amount().scale()).isEqualTo(2);
    }

    @Test
    void currencyDefaultsToTheSourceAccountCurrency() {
        givenCreated(transfer(TransferStatus.COMPLETED), true);

        orchestrator.create(userId, KEY, request("10.00", null));

        ArgumentCaptor<CreateTransferCommand> captor = ArgumentCaptor.forClass(CreateTransferCommand.class);
        verify(registry).createOrGet(captor.capture());
        assertThat(captor.getValue().currency()).isEqualTo("RUB");
    }

    @Test
    void transferToTheSameAccountIsRejectedBeforeAnythingIsStored() {
        when(accounts.getByNumber(to.getNumber())).thenReturn(from);

        assertBusinessRule(() -> orchestrator.create(userId, KEY, request()), "SAME_ACCOUNT");

        assertNothingWasPersisted();
    }

    @Test
    void foreignSourceAccountIsRejectedBeforeAnythingIsStored() {
        when(accounts.requireOwned(from.getNumber(), userId)).thenThrow(new NotFoundException("ACCOUNT_NOT_FOUND", "x"));

        assertNotFound(() -> orchestrator.create(userId, KEY, request()), "ACCOUNT_NOT_FOUND");

        assertNothingWasPersisted();
    }

    @Test
    void unknownDestinationAccountIsRejectedBeforeAnythingIsStored() {
        when(accounts.getByNumber(to.getNumber())).thenThrow(new NotFoundException("ACCOUNT_NOT_FOUND", "x"));

        assertNotFound(() -> orchestrator.create(userId, KEY, request()), "ACCOUNT_NOT_FOUND");

        assertNothingWasPersisted();
    }

    @Test
    void requestCurrencyDifferentFromTheSourceAccountIsRejected() {
        assertBusinessRule(() -> orchestrator.create(userId, KEY, request("10.00", "USD")), "CURRENCY_MISMATCH");

        assertNothingWasPersisted();
    }

    @Test
    void destinationAccountInAnotherCurrencyIsRejected() {
        Account euroAccount = anAccount().currency("EUR").build();
        when(accounts.getByNumber(to.getNumber())).thenReturn(euroAccount);

        assertBusinessRule(() -> orchestrator.create(userId, KEY, request()), "CURRENCY_MISMATCH");

        assertNothingWasPersisted();
    }

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "CLOSED"})
    void inactiveSourceAccountIsRejected(AccountStatus status) {
        Account inactive = anAccount().owner(userId).status(status).build();
        when(accounts.requireOwned(from.getNumber(), userId)).thenReturn(inactive);

        assertBusinessRule(() -> orchestrator.create(userId, KEY, request()), "ACCOUNT_NOT_ACTIVE");

        assertNothingWasPersisted();
    }

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "CLOSED"})
    void inactiveDestinationAccountIsRejected(AccountStatus status) {
        Account inactive = anAccount().status(status).build();
        when(accounts.getByNumber(to.getNumber())).thenReturn(inactive);

        assertBusinessRule(() -> orchestrator.create(userId, KEY, request()), "ACCOUNT_NOT_ACTIVE");

        assertNothingWasPersisted();
    }

    @Test
    void correctCodeSettlesTheChallengedTransferThroughGatewayAndExecutor() {
        Transfer challenged = transfer(TransferStatus.CHALLENGED);
        when(registry.verifyOtp(challenged.getId(), userId, "123456")).thenReturn(OtpCheck.OK);
        when(transfers.findByIdAndInitiatorId(challenged.getId(), userId)).thenReturn(Optional.of(challenged));
        givenGateway(challenged, APPROVED);
        when(executor.execute(challenged.getId(), null)).thenReturn(sameTransferIn(challenged, TransferStatus.COMPLETED));

        TransferView view = orchestrator.confirm(userId, challenged.getId(), "123456");

        InOrder order = inOrder(registry, gateway, executor);
        order.verify(registry).verifyOtp(challenged.getId(), userId, "123456");
        order.verify(gateway).authorize(challenged.getId(), challenged.getAmount(), "RUB");
        order.verify(executor).execute(challenged.getId(), null);
        assertThat(view.status()).isEqualTo(TransferStatus.COMPLETED);
    }

    @Test
    void confirmationOfAnAlreadyCompletedTransferIsIdempotent() {
        Transfer completed = transfer(TransferStatus.COMPLETED);
        when(registry.verifyOtp(completed.getId(), userId, "123456")).thenReturn(OtpCheck.OK);
        when(transfers.findByIdAndInitiatorId(completed.getId(), userId)).thenReturn(Optional.of(completed));

        TransferView view = orchestrator.confirm(userId, completed.getId(), "123456");

        assertThat(view.status()).isEqualTo(TransferStatus.COMPLETED);
        verifyNoInteractions(gateway, executor);
    }

    @ParameterizedTest
    @CsvSource({"WRONG, OTP_INVALID", "EXPIRED, OTP_EXPIRED", "LOCKED, OTP_ATTEMPTS_EXCEEDED"})
    void failedOtpCheckIsReportedWithItsErrorCodeAndNothingIsSettled(OtpCheck check, String code) {
        UUID transferId = UUID.randomUUID();
        when(registry.verifyOtp(transferId, userId, "000000")).thenReturn(check);

        assertBusinessRule(() -> orchestrator.confirm(userId, transferId, "000000"), code);

        verifyNoInteractions(gateway, executor, transfers);
    }

    @Test
    void transferNotAwaitingConfirmationIsReportedAsConflict() {
        UUID transferId = UUID.randomUUID();
        when(registry.verifyOtp(transferId, userId, "123456")).thenReturn(OtpCheck.NOT_CONFIRMABLE);

        assertApiError(() -> orchestrator.confirm(userId, transferId, "123456"),
                HttpStatus.CONFLICT, "TRANSFER_NOT_CONFIRMABLE");

        verifyNoInteractions(gateway, executor);
    }

    @Test
    void transferThatDisappearedAfterTheOtpCheckIsNotFound() {
        UUID transferId = UUID.randomUUID();
        when(registry.verifyOtp(transferId, userId, "123456")).thenReturn(OtpCheck.OK);
        when(transfers.findByIdAndInitiatorId(transferId, userId)).thenReturn(Optional.empty());

        assertNotFound(() -> orchestrator.confirm(userId, transferId, "123456"), "TRANSFER_NOT_FOUND");
    }

    @Test
    void declinedByGatewayOnConfirmationFailsTheTransfer() {
        Transfer challenged = transfer(TransferStatus.CHALLENGED);
        when(registry.verifyOtp(challenged.getId(), userId, "123456")).thenReturn(OtpCheck.OK);
        when(transfers.findByIdAndInitiatorId(challenged.getId(), userId)).thenReturn(Optional.of(challenged));
        givenGateway(challenged, DECLINED);
        when(registry.fail(eq(challenged.getId()), eq("GATEWAY_DECLINED"), isNull()))
                .thenReturn(sameTransferIn(challenged, TransferStatus.FAILED));

        TransferView view = orchestrator.confirm(userId, challenged.getId(), "123456");

        assertThat(view.status()).isEqualTo(TransferStatus.FAILED);
        verify(executor, never()).execute(any(), any());
    }

    @Test
    void businessErrorOnConfirmationFailsTheTransferWithItsCode() {
        Transfer challenged = transfer(TransferStatus.CHALLENGED);
        when(registry.verifyOtp(challenged.getId(), userId, "123456")).thenReturn(OtpCheck.OK);
        when(transfers.findByIdAndInitiatorId(challenged.getId(), userId)).thenReturn(Optional.of(challenged));
        givenGateway(challenged, APPROVED);
        when(executor.execute(challenged.getId(), null)).thenThrow(new BusinessRuleException("DAILY_LIMIT_EXCEEDED", "x"));
        when(registry.fail(eq(challenged.getId()), eq("DAILY_LIMIT_EXCEEDED"), isNull()))
                .thenReturn(sameTransferIn(challenged, TransferStatus.FAILED));

        TransferView view = orchestrator.confirm(userId, challenged.getId(), "123456");

        assertThat(view.status()).isEqualTo(TransferStatus.FAILED);
    }

    @Test
    void getReturnsTheViewOfAnOwnedTransfer() {
        Transfer transfer = transfer(TransferStatus.COMPLETED);
        when(transfers.findByIdAndInitiatorId(transfer.getId(), userId)).thenReturn(Optional.of(transfer));

        TransferView view = orchestrator.get(userId, transfer.getId());

        assertThat(view.id()).isEqualTo(transfer.getId());
        assertThat(view.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(view.fromAccount()).isEqualTo(from.getNumber());
        assertThat(view.toAccount()).isEqualTo(to.getNumber());
    }

    @Test
    void getOfAnotherUsersTransferIsNotFound() {
        UUID transferId = UUID.randomUUID();
        when(transfers.findByIdAndInitiatorId(transferId, userId)).thenReturn(Optional.empty());

        assertNotFound(() -> orchestrator.get(userId, transferId), "TRANSFER_NOT_FOUND");
    }
}
