package ru.bank.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static ru.bank.support.AccountBuilder.anAccount;
import static ru.bank.support.ErrorAssertions.assertBusinessRule;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.account.AccountStatus;
import ru.bank.account.AccountType;

class LedgerServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-10T15:30:00Z");
    private static final Instant START_OF_DAY = Instant.parse("2026-03-10T00:00:00Z");
    private static final String CURRENCY = "RUB";

    private final AccountService accounts = mock(AccountService.class);
    private final LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
    private final UUID transferId = UUID.randomUUID();

    private LedgerService ledger;

    @BeforeEach
    void setUp() {
        ledger = new LedgerService(accounts, entries, Clock.fixed(NOW, ZoneOffset.UTC));
        when(entries.sumSince(any(), any(), any())).thenReturn(BigDecimal.ZERO);
    }

    private void givenLocked(Account... locked) {
        when(accounts.lockForUpdate(any())).thenReturn(List.of(locked));
    }

    private void post(Account from, Account to, String amount) {
        ledger.post(transferId, from.getId(), to.getId(), new BigDecimal(amount), CURRENCY);
    }

    private void postLocked(Account from, Account to, String amount) {
        givenLocked(from, to);
        post(from, to, amount);
    }

    private List<LedgerEntry> savedEntries() {
        ArgumentCaptor<LedgerEntry> captor = ArgumentCaptor.forClass(LedgerEntry.class);
        verify(entries, times(2)).save(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void postMovesTheAmountFromSourceToDestination() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().balance("50.00").build();

        postLocked(from, to, "300.00");

        assertThat(from.getBalance()).isEqualByComparingTo("700.00");
        assertThat(to.getBalance()).isEqualByComparingTo("350.00");
    }

    @Test
    void postRecordsDebitOfTheSourceWithItsBalanceAfter() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().balance("50.00").build();

        postLocked(from, to, "300.00");

        LedgerEntry debit = savedEntries().get(0);
        assertThat(debit.getDirection()).isEqualTo(Direction.DEBIT);
        assertThat(debit.getAccountId()).isEqualTo(from.getId());
        assertThat(debit.getTransferId()).isEqualTo(transferId);
        assertThat(debit.getAmount()).isEqualByComparingTo("300.00");
        assertThat(debit.getBalanceAfter()).isEqualByComparingTo("700.00");
        assertThat(debit.getCreatedAt()).isEqualTo(NOW);
    }

    @Test
    void postRecordsCreditOfTheDestinationWithItsBalanceAfter() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().balance("50.00").build();

        postLocked(from, to, "300.00");

        LedgerEntry credit = savedEntries().get(1);
        assertThat(credit.getDirection()).isEqualTo(Direction.CREDIT);
        assertThat(credit.getAccountId()).isEqualTo(to.getId());
        assertThat(credit.getTransferId()).isEqualTo(transferId);
        assertThat(credit.getAmount()).isEqualByComparingTo("300.00");
        assertThat(credit.getBalanceAfter()).isEqualByComparingTo("350.00");
        assertThat(credit.getCreatedAt()).isEqualTo(NOW);
    }

    @Test
    void postLocksBothAccountsInASingleCall() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().build();

        postLocked(from, to, "1.00");

        verify(accounts).lockForUpdate(List.of(from.getId(), to.getId()));
    }

    @Test
    void wholeBalanceCanBeTransferred() {
        Account from = anAccount().balance("250.00").build();
        Account to = anAccount().build();

        postLocked(from, to, "250.00");

        assertThat(from.getBalance()).isEqualByComparingTo("0.00");
    }

    @Test
    void amountAboveTheBalanceIsRejectedWithoutChangingAnything() {
        Account from = anAccount().balance("100.00").build();
        Account to = anAccount().balance("10.00").build();

        assertBusinessRule(() -> postLocked(from, to, "100.01"), "INSUFFICIENT_FUNDS");

        assertThat(from.getBalance()).isEqualByComparingTo("100.00");
        assertThat(to.getBalance()).isEqualByComparingTo("10.00");
        verify(entries, never()).save(any());
    }

    @Test
    void amountEqualToThePerTransferLimitIsAllowed() {
        Account from = anAccount().balance("5000.00").perTransferLimit("1000.00").build();
        Account to = anAccount().build();

        postLocked(from, to, "1000.00");

        assertThat(from.getBalance()).isEqualByComparingTo("4000.00");
    }

    @Test
    void amountAboveThePerTransferLimitIsRejected() {
        Account from = anAccount().balance("5000.00").perTransferLimit("1000.00").build();
        Account to = anAccount().build();

        assertBusinessRule(() -> postLocked(from, to, "1000.01"), "PER_TRANSFER_LIMIT_EXCEEDED");

        verify(entries, never()).save(any());
    }

    @Test
    void perTransferLimitIsCheckedBeforeTheBalance() {
        Account from = anAccount().balance("10.00").perTransferLimit("100.00").build();
        Account to = anAccount().build();

        assertBusinessRule(() -> postLocked(from, to, "500.00"), "PER_TRANSFER_LIMIT_EXCEEDED");
    }

    @Test
    void dailyTotalEqualToTheDailyLimitIsAllowed() {
        Account from = anAccount().balance("5000.00").dailyLimit("1000.00").build();
        Account to = anAccount().build();
        when(entries.sumSince(from.getId(), Direction.DEBIT, START_OF_DAY)).thenReturn(new BigDecimal("800.00"));

        postLocked(from, to, "200.00");

        assertThat(from.getBalance()).isEqualByComparingTo("4800.00");
    }

    @Test
    void dailyTotalAboveTheDailyLimitIsRejected() {
        Account from = anAccount().balance("5000.00").dailyLimit("1000.00").build();
        Account to = anAccount().build();
        when(entries.sumSince(from.getId(), Direction.DEBIT, START_OF_DAY)).thenReturn(new BigDecimal("800.00"));

        assertBusinessRule(() -> postLocked(from, to, "200.01"), "DAILY_LIMIT_EXCEEDED");

        assertThat(from.getBalance()).isEqualByComparingTo("5000.00");
        verify(entries, never()).save(any());
    }

    @Test
    void dailyLimitCountsDebitsSinceTheStartOfTheCurrentUtcDay() {
        Account from = anAccount().balance("5000.00").build();
        Account to = anAccount().build();

        postLocked(from, to, "10.00");

        verify(entries).sumSince(from.getId(), Direction.DEBIT, START_OF_DAY);
    }

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "CLOSED"})
    void inactiveSourceAccountIsRejected(AccountStatus status) {
        Account from = anAccount().balance("1000.00").status(status).build();
        Account to = anAccount().build();

        assertBusinessRule(() -> postLocked(from, to, "10.00"), "ACCOUNT_NOT_ACTIVE");

        verify(entries, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, names = {"BLOCKED", "CLOSED"})
    void inactiveDestinationAccountIsRejected(AccountStatus status) {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().status(status).build();

        assertBusinessRule(() -> postLocked(from, to, "10.00"), "ACCOUNT_NOT_ACTIVE");

        assertThat(from.getBalance()).isEqualByComparingTo("1000.00");
    }

    @Test
    void sourceInAnotherCurrencyIsRejected() {
        Account from = anAccount().currency("EUR").balance("1000.00").build();
        Account to = anAccount().build();

        assertBusinessRule(() -> postLocked(from, to, "10.00"), "CURRENCY_MISMATCH");
    }

    @Test
    void destinationInAnotherCurrencyIsRejected() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().currency("USD").build();

        assertBusinessRule(() -> postLocked(from, to, "10.00"), "CURRENCY_MISMATCH");
    }

    @Test
    void missingSourceAccountIsRejected() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().build();
        givenLocked(to);

        assertBusinessRule(() -> post(from, to, "10.00"), "ACCOUNT_NOT_FOUND");
    }

    @Test
    void missingDestinationAccountIsRejected() {
        Account from = anAccount().balance("1000.00").build();
        Account to = anAccount().build();
        givenLocked(from);

        assertBusinessRule(() -> post(from, to, "10.00"), "ACCOUNT_NOT_FOUND");

        assertThat(from.getBalance()).isEqualByComparingTo("1000.00");
    }

    @Test
    void systemAccountMayGoNegative() {
        Account from = anAccount().type(AccountType.SYSTEM).balance("0.00").build();
        Account to = anAccount().build();

        postLocked(from, to, "400.00");

        assertThat(from.getBalance()).isEqualByComparingTo("-400.00");
        assertThat(to.getBalance()).isEqualByComparingTo("400.00");
    }

    @Test
    void systemAccountIsNotSubjectToCustomerLimits() {
        Account from = anAccount().type(AccountType.SYSTEM).perTransferLimit("1.00").dailyLimit("1.00").build();
        Account to = anAccount().build();

        postLocked(from, to, "5000.00");

        verify(entries, never()).sumSince(any(), any(), any());
        assertThat(to.getBalance()).isEqualByComparingTo("5000.00");
    }

    @Test
    void rejectedPostNeverTouchesTheRepositoryBeyondTheDailyTotalLookup() {
        Account from = anAccount().balance("1.00").build();
        Account to = anAccount().build();

        assertBusinessRule(() -> postLocked(from, to, "2.00"), "INSUFFICIENT_FUNDS");

        verify(entries).sumSince(from.getId(), Direction.DEBIT, START_OF_DAY);
        verifyNoMoreInteractions(entries);
    }
}
