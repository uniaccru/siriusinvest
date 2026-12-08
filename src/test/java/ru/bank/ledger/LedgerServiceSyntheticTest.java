package ru.bank.ledger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.account.AccountType;

class LedgerServiceSyntheticTest {
    @Test
    void fundingCreatesBalancedEntriesAndMatchingAccountBalances() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        BigDecimal limit = new BigDecimal("1000000.00");
        Account system = new Account("30100000000000000000", UUID.randomUUID(), AccountType.SYSTEM, "RUB", limit, limit, now);
        Account customer = new Account("40817000000000000001", UUID.randomUUID(), AccountType.CUSTOMER, "RUB", limit, limit, now);
        UUID systemId = UUID.randomUUID(), customerId = UUID.randomUUID(), transferId = UUID.randomUUID();
        ReflectionTestUtils.setField(system, "id", systemId);
        ReflectionTestUtils.setField(customer, "id", customerId);
        AccountService accounts = mock(AccountService.class);
        LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
        when(accounts.lockForUpdate(any())).thenReturn(List.of(system, customer));
        LedgerService ledger = new LedgerService(accounts, entries, Clock.fixed(now, ZoneOffset.UTC));
        BigDecimal amount = new BigDecimal("12345.00");
        Instant historical = now.minusSeconds(86400);
        new SyntheticLedgerService(ledger).post(transferId, systemId, customerId, amount, "RUB", historical);
        ArgumentCaptor<LedgerEntry> captured = ArgumentCaptor.forClass(LedgerEntry.class);
        verify(entries, times(2)).save(captured.capture());
        LedgerEntry debit = captured.getAllValues().get(0), credit = captured.getAllValues().get(1);
        assertEquals(historical, debit.getCreatedAt());
        assertEquals(historical, credit.getCreatedAt());
        assertEquals(Direction.DEBIT, debit.getDirection());
        assertEquals(Direction.CREDIT, credit.getDirection());
        assertEquals(transferId, debit.getTransferId());
        assertEquals(transferId, credit.getTransferId());
        assertEquals(systemId, debit.getAccountId());
        assertEquals(customerId, credit.getAccountId());
        assertEquals(amount, debit.getAmount());
        assertEquals(amount, credit.getAmount());
        assertEquals(amount.negate(), system.getBalance());
        assertEquals(amount, customer.getBalance());
        assertEquals(system.getBalance(), debit.getBalanceAfter());
        assertEquals(customer.getBalance(), credit.getBalanceAfter());
    }
}
