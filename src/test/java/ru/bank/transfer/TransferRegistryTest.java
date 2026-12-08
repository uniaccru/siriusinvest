package ru.bank.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.bank.support.AccountBuilder.anAccount;
import static ru.bank.support.ErrorAssertions.assertApiError;
import static ru.bank.support.ErrorAssertions.assertNotFound;
import static ru.bank.support.TransferBuilder.aTransfer;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import ru.bank.account.Account;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.common.Masks;
import ru.bank.config.AppProperties;
import ru.bank.risk.Decision;
import ru.bank.risk.RiskResult;
import ru.bank.support.MutableClock;
import ru.bank.support.TestProps;
import ru.bank.support.TransferBuilder;

class TransferRegistryTest {

    private static final Instant NOW = TransferBuilder.CREATED_AT;
    private static final Duration OTP_TTL = Duration.ofMinutes(5);
    private static final int MAX_OTP_ATTEMPTS = 3;
    private static final String KEY = "idempotency-key-1";

    private final TransferRepository repo = mock(TransferRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final MutableClock clock = new MutableClock(NOW);
    private final AppProperties props = TestProps.with(new AppProperties.Otp(OTP_TTL, MAX_OTP_ATTEMPTS), null, null);
    private final OtpService otp = new OtpService(props);
    private final UUID userId = UUID.randomUUID();
    private final Account from = anAccount().owner(userId).build();
    private final Account to = anAccount().build();

    private TransferRegistry registry;

    private enum Change { AMOUNT, SOURCE, DESTINATION, CURRENCY }

    private record Challenged(Transfer transfer, String code) {}

    @BeforeEach
    void setUp() {
        registry = new TransferRegistry(repo, audit, otp, clock, props);
        when(repo.saveAndFlush(any(Transfer.class))).thenAnswer(invocation -> {
            Transfer saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", UUID.randomUUID());
            return saved;
        });
    }

    private CreateTransferCommand command() {
        return new CreateTransferCommand(userId, KEY, from, to, new BigDecimal("150.00"), "RUB");
    }

    private CreateTransferCommand changed(CreateTransferCommand base, Change change) {
        return switch (change) {
            case AMOUNT -> new CreateTransferCommand(userId, KEY, base.from(), base.to(), new BigDecimal("150.01"), "RUB");
            case SOURCE -> new CreateTransferCommand(userId, KEY, anAccount().owner(userId).build(), base.to(), base.amount(), "RUB");
            case DESTINATION -> new CreateTransferCommand(userId, KEY, base.from(), anAccount().build(), base.amount(), "RUB");
            case CURRENCY -> new CreateTransferCommand(userId, KEY, base.from(), base.to(), base.amount(), "USD");
        };
    }

    private RiskResult risk(Decision decision) {
        return new RiskResult(decision, List.of("AMOUNT_REQUIRES_CONFIRMATION"), 0.7, "model-1");
    }

    private Transfer stored(TransferStatus status) {
        Transfer transfer = aTransfer().from(from).to(to).initiator(userId).status(status).build();
        when(repo.lockById(transfer.getId())).thenReturn(Optional.of(transfer));
        return transfer;
    }

    private Challenged challenged() {
        Transfer transfer = stored(TransferStatus.CREATED);
        TransferRegistry.ChallengeResult result = registry.challenge(transfer.getId(), risk(Decision.CHALLENGE));
        clearInvocations(audit);
        return new Challenged(result.transfer(), result.otpCode());
    }

    private static String anyWrongCodeFor(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    private OtpCheck confirmWith(Transfer transfer, String code) {
        return registry.verifyOtp(transfer.getId(), userId, code);
    }

    private void verifyAudit(String type, Transfer transfer, Map<String, Object> details) {
        verify(audit).record(eq(type), eq(userId.toString()), eq(transfer.getId().toString()), eq(details));
    }

    @Test
    void newRequestIsSavedAndReportedAsNew() {
        TransferRegistry.Created created = registry.createOrGet(command());

        assertThat(created.isNew()).isTrue();
        ArgumentCaptor<Transfer> saved = ArgumentCaptor.forClass(Transfer.class);
        verify(repo).saveAndFlush(saved.capture());
        Transfer transfer = saved.getValue();
        assertThat(transfer).isSameAs(created.transfer());
        assertThat(transfer.getStatus()).isEqualTo(TransferStatus.CREATED);
        assertThat(transfer.getIdempotencyKey()).isEqualTo(KEY);
        assertThat(transfer.getInitiatorId()).isEqualTo(userId);
        assertThat(transfer.getFromAccountId()).isEqualTo(from.getId());
        assertThat(transfer.getToAccountId()).isEqualTo(to.getId());
        assertThat(transfer.getAmount()).isEqualByComparingTo("150.00");
        assertThat(transfer.getCreatedAt()).isEqualTo(NOW);
        assertThat(transfer.getRequestHash()).matches("[0-9a-f]{64}");
    }

    @Test
    void newRequestIsAuditedWithMaskedAccountNumbers() {
        TransferRegistry.Created created = registry.createOrGet(command());

        verifyAudit(AuditEventType.TRANSFER_CREATED, created.transfer(), Map.of(
                "from", Masks.account(from.getNumber()),
                "to", Masks.account(to.getNumber()),
                "amount", "150.00",
                "currency", "RUB"));
    }

    @Test
    void repeatedIdenticalRequestReturnsTheExistingTransferWithoutSavingAgain() {
        TransferRegistry.Created first = registry.createOrGet(command());
        when(repo.findByInitiatorIdAndIdempotencyKey(userId, KEY)).thenReturn(Optional.of(first.transfer()));

        TransferRegistry.Created second = registry.createOrGet(command());

        assertThat(second.isNew()).isFalse();
        assertThat(second.transfer()).isSameAs(first.transfer());
        verify(repo, times(1)).saveAndFlush(any(Transfer.class));
        verify(audit, times(1)).record(any(), any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void sameKeyWithDifferentRequestIsRejected(Change change) {
        TransferRegistry.Created first = registry.createOrGet(command());
        when(repo.findByInitiatorIdAndIdempotencyKey(userId, KEY)).thenReturn(Optional.of(first.transfer()));
        CreateTransferCommand different = changed(command(), change);

        assertApiError(() -> registry.createOrGet(different), HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED");

        verify(repo, times(1)).saveAndFlush(any(Transfer.class));
    }

    @Test
    void existingTransferIsReturnedForTheSameRequestAfterARace() {
        TransferRegistry.Created first = registry.createOrGet(command());
        when(repo.findByInitiatorIdAndIdempotencyKey(userId, KEY)).thenReturn(Optional.of(first.transfer()));

        assertThat(registry.getExisting(command())).isSameAs(first.transfer());
    }

    @Test
    void existingTransferWithDifferentRequestIsRejectedAfterARace() {
        TransferRegistry.Created first = registry.createOrGet(command());
        when(repo.findByInitiatorIdAndIdempotencyKey(userId, KEY)).thenReturn(Optional.of(first.transfer()));

        assertApiError(() -> registry.getExisting(changed(command(), Change.AMOUNT)),
                HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void missingExistingTransferAfterARaceIsAnInternalError() {
        when(repo.findByInitiatorIdAndIdempotencyKey(userId, KEY)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> registry.getExisting(command()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectMovesCreatedTransferToRejectedAndAuditsTheReasons() {
        Transfer transfer = stored(TransferStatus.CREATED);
        RiskResult risk = risk(Decision.DENY);

        Transfer result = registry.reject(transfer.getId(), risk);

        assertThat(result.getStatus()).isEqualTo(TransferStatus.REJECTED);
        assertThat(result.getFailureReason()).isEqualTo("RISK_DENIED");
        assertThat(result.getRiskDecision()).isEqualTo(Decision.DENY);
        verifyAudit(AuditEventType.TRANSFER_REJECTED, transfer, Map.of("reasons", risk.reasons()));
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"CHALLENGED", "COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void rejectDoesNothingWhenTheTransferIsNotJustCreated(TransferStatus status) {
        Transfer transfer = stored(status);

        Transfer result = registry.reject(transfer.getId(), risk(Decision.DENY));

        assertThat(result.getStatus()).isEqualTo(status);
        verifyNoInteractions(audit);
    }

    @Test
    void challengeMovesCreatedTransferToChallengedWithAnOtp() {
        Transfer transfer = stored(TransferStatus.CREATED);

        TransferRegistry.ChallengeResult result = registry.challenge(transfer.getId(), risk(Decision.CHALLENGE));

        assertThat(result.transfer().getStatus()).isEqualTo(TransferStatus.CHALLENGED);
        assertThat(result.otpCode()).matches("\\d{6}");
        assertThat(otp.matches(transfer.getId(), result.otpCode(), result.transfer().getOtpHash())).isTrue();
        assertThat(result.transfer().getOtpExpiresAt()).isEqualTo(NOW.plus(OTP_TTL));
        assertThat(result.transfer().getRiskDecision()).isEqualTo(Decision.CHALLENGE);
    }

    @Test
    void challengeNeverStoresThePlainOtp() {
        Transfer transfer = stored(TransferStatus.CREATED);

        TransferRegistry.ChallengeResult result = registry.challenge(transfer.getId(), risk(Decision.CHALLENGE));

        assertThat(result.transfer().getOtpHash()).isNotEqualTo(result.otpCode());
    }

    @Test
    void challengeIsAudited() {
        Transfer transfer = stored(TransferStatus.CREATED);
        RiskResult risk = risk(Decision.CHALLENGE);

        registry.challenge(transfer.getId(), risk);

        verifyAudit(AuditEventType.TRANSFER_CHALLENGED, transfer, Map.of("reasons", risk.reasons()));
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"CHALLENGED", "COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void challengeIssuesNoCodeWhenTheTransferIsNotJustCreated(TransferStatus status) {
        Transfer transfer = stored(status);

        TransferRegistry.ChallengeResult result = registry.challenge(transfer.getId(), risk(Decision.CHALLENGE));

        assertThat(result.otpCode()).isNull();
        assertThat(result.transfer().getStatus()).isEqualTo(status);
        verifyNoInteractions(audit);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"CREATED", "CHALLENGED"})
    void failMovesOpenTransferToFailedAndAuditsTheReason(TransferStatus status) {
        Transfer transfer = stored(status);

        Transfer result = registry.fail(transfer.getId(), "INSUFFICIENT_FUNDS", risk(Decision.ALLOW));

        assertThat(result.getStatus()).isEqualTo(TransferStatus.FAILED);
        assertThat(result.getFailureReason()).isEqualTo("INSUFFICIENT_FUNDS");
        verifyAudit(AuditEventType.TRANSFER_FAILED, transfer, Map.of("reason", "INSUFFICIENT_FUNDS"));
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"COMPLETED", "REJECTED", "FAILED", "EXPIRED"})
    void failDoesNothingForFinishedTransfers(TransferStatus status) {
        Transfer transfer = stored(status);

        Transfer result = registry.fail(transfer.getId(), "INSUFFICIENT_FUNDS", null);

        assertThat(result.getStatus()).isEqualTo(status);
        assertThat(result.getFailureReason()).isNull();
        verifyNoInteractions(audit);
    }

    @Test
    void unknownTransferCannotBeRejected() {
        when(repo.lockById(any())).thenReturn(Optional.empty());

        assertNotFound(() -> registry.reject(UUID.randomUUID(), risk(Decision.DENY)), "TRANSFER_NOT_FOUND");
    }

    @Test
    void unknownTransferCannotBeChallenged() {
        when(repo.lockById(any())).thenReturn(Optional.empty());

        assertNotFound(() -> registry.challenge(UUID.randomUUID(), risk(Decision.CHALLENGE)), "TRANSFER_NOT_FOUND");
    }

    @Test
    void unknownTransferCannotBeFailed() {
        when(repo.lockById(any())).thenReturn(Optional.empty());

        assertNotFound(() -> registry.fail(UUID.randomUUID(), "X", null), "TRANSFER_NOT_FOUND");
    }

    @Test
    void correctCodeConfirmsTheTransferAndIsAudited() {
        Challenged challenged = challenged();

        OtpCheck result = confirmWith(challenged.transfer(), challenged.code());

        assertThat(result).isEqualTo(OtpCheck.OK);
        assertThat(challenged.transfer().getOtpAttempts()).isZero();
        verifyAudit(AuditEventType.OTP_CONFIRMED, challenged.transfer(), Map.of());
    }

    @Test
    void wrongCodeIsCountedAndAudited() {
        Challenged challenged = challenged();

        OtpCheck result = confirmWith(challenged.transfer(), anyWrongCodeFor(challenged.code()));

        assertThat(result).isEqualTo(OtpCheck.WRONG);
        assertThat(challenged.transfer().getOtpAttempts()).isEqualTo(1);
        verifyAudit(AuditEventType.OTP_FAILED, challenged.transfer(), Map.of("attempts", 1, "locked", false));
    }

    @Test
    void wrongCodeBelowTheAttemptLimitKeepsTheTransferConfirmable() {
        Challenged challenged = challenged();

        for (int attempt = 1; attempt < MAX_OTP_ATTEMPTS; attempt++) {
            assertThat(confirmWith(challenged.transfer(), anyWrongCodeFor(challenged.code()))).isEqualTo(OtpCheck.WRONG);
        }

        assertThat(challenged.transfer().getStatus()).isEqualTo(TransferStatus.CHALLENGED);
    }

    @Test
    void correctCodeStillWorksAfterWrongAttemptsBelowTheLimit() {
        Challenged challenged = challenged();
        confirmWith(challenged.transfer(), anyWrongCodeFor(challenged.code()));

        assertThat(confirmWith(challenged.transfer(), challenged.code())).isEqualTo(OtpCheck.OK);
    }

    @Test
    void reachingTheAttemptLimitLocksAndRejectsTheTransfer() {
        Challenged challenged = challenged();
        for (int attempt = 1; attempt < MAX_OTP_ATTEMPTS; attempt++) {
            confirmWith(challenged.transfer(), anyWrongCodeFor(challenged.code()));
        }

        OtpCheck result = confirmWith(challenged.transfer(), anyWrongCodeFor(challenged.code()));

        assertThat(result).isEqualTo(OtpCheck.LOCKED);
        assertThat(challenged.transfer().getStatus()).isEqualTo(TransferStatus.REJECTED);
        assertThat(challenged.transfer().getFailureReason()).isEqualTo("OTP_ATTEMPTS_EXCEEDED");
        verifyAudit(AuditEventType.OTP_FAILED, challenged.transfer(), Map.of("attempts", MAX_OTP_ATTEMPTS, "locked", true));
    }

    @Test
    void correctCodeIsNotAcceptedAfterTheTransferWasLocked() {
        Challenged challenged = challenged();
        for (int attempt = 1; attempt <= MAX_OTP_ATTEMPTS; attempt++) {
            confirmWith(challenged.transfer(), anyWrongCodeFor(challenged.code()));
        }

        assertThat(confirmWith(challenged.transfer(), challenged.code())).isEqualTo(OtpCheck.NOT_CONFIRMABLE);
    }

    @Test
    void expiredCodeExpiresTheTransferEvenWhenTheCodeIsCorrect() {
        Challenged challenged = challenged();
        clock.advance(OTP_TTL.plusSeconds(1));

        OtpCheck result = confirmWith(challenged.transfer(), challenged.code());

        assertThat(result).isEqualTo(OtpCheck.EXPIRED);
        assertThat(challenged.transfer().getStatus()).isEqualTo(TransferStatus.EXPIRED);
        assertThat(challenged.transfer().getFailureReason()).isEqualTo("OTP_EXPIRED");
        verifyAudit(AuditEventType.TRANSFER_EXPIRED, challenged.transfer(), Map.of());
    }

    @Test
    void codeIsStillValidExactlyAtTheExpiryInstant() {
        Challenged challenged = challenged();
        clock.advance(OTP_TTL);

        assertThat(confirmWith(challenged.transfer(), challenged.code())).isEqualTo(OtpCheck.OK);
    }

    @Test
    void completedTransferConfirmsIdempotentlyWithoutAudit() {
        Transfer transfer = stored(TransferStatus.COMPLETED);

        assertThat(confirmWith(transfer, "123456")).isEqualTo(OtpCheck.OK);

        verifyNoInteractions(audit);
    }

    @ParameterizedTest
    @EnumSource(value = TransferStatus.class, names = {"CREATED", "REJECTED", "FAILED", "EXPIRED"})
    void transferNotAwaitingConfirmationCannotBeConfirmed(TransferStatus status) {
        Transfer transfer = stored(status);

        assertThat(confirmWith(transfer, "123456")).isEqualTo(OtpCheck.NOT_CONFIRMABLE);

        verifyNoInteractions(audit);
    }

    @Test
    void unknownTransferCannotBeConfirmed() {
        when(repo.lockById(any())).thenReturn(Optional.empty());

        assertNotFound(() -> registry.verifyOtp(UUID.randomUUID(), userId, "123456"), "TRANSFER_NOT_FOUND");
    }

    @Test
    void transferOfAnotherUserLooksLikeAnUnknownTransfer() {
        Challenged challenged = challenged();

        assertNotFound(() -> registry.verifyOtp(challenged.transfer().getId(), UUID.randomUUID(), challenged.code()),
                "TRANSFER_NOT_FOUND");

        assertThat(challenged.transfer().getStatus()).isEqualTo(TransferStatus.CHALLENGED);
    }
}
