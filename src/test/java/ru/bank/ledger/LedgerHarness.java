package ru.bank.ledger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static ru.bank.support.AccountBuilder.anAccount;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.common.BusinessRuleException;

final class LedgerHarness {

    static final Instant NOW = Instant.parse("2026-03-10T15:30:00Z");
    static final String CURRENCY = "RUB";

    record Op(int from, int to, long cents) {

        BigDecimal amount() {
            return BigDecimal.valueOf(cents, 2);
        }
    }

    private final List<Account> accounts = new ArrayList<>();
    private final Map<UUID, BigDecimal> initialBalances = new HashMap<>();
    private final List<LedgerEntry> savedEntries = new ArrayList<>();
    private final LedgerService ledger;

    LedgerHarness(int accountCount, String initialBalance, String perTransferLimit, String dailyLimit) {
        for (int i = 0; i < accountCount; i++) {
            Account account = anAccount().balance(initialBalance).perTransferLimit(perTransferLimit)
                    .dailyLimit(dailyLimit).build();
            accounts.add(account);
            initialBalances.put(account.getId(), account.getBalance());
        }
        AccountService accountService = mock(AccountService.class);
        when(accountService.lockForUpdate(any())).thenAnswer(invocation -> {
            Collection<UUID> ids = invocation.getArgument(0);
            return accounts.stream().filter(account -> ids.contains(account.getId()))
                    .sorted(Comparator.comparing(Account::getId)).toList();
        });
        LedgerEntryRepository repository = mock(LedgerEntryRepository.class);
        when(repository.save(any(LedgerEntry.class))).thenAnswer(invocation -> {
            LedgerEntry entry = invocation.getArgument(0);
            savedEntries.add(entry);
            return entry;
        });
        when(repository.sumSince(any(), any(), any())).thenAnswer(invocation -> {
            UUID accountId = invocation.getArgument(0);
            Direction direction = invocation.getArgument(1);
            Instant since = invocation.getArgument(2);
            return savedEntries.stream()
                    .filter(entry -> entry.getAccountId().equals(accountId))
                    .filter(entry -> entry.getDirection() == direction)
                    .filter(entry -> !entry.getCreatedAt().isBefore(since))
                    .map(LedgerEntry::getAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        });
        ledger = new LedgerService(accountService, repository, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    boolean apply(Op op) {
        try {
            ledger.post(UUID.randomUUID(), accounts.get(op.from()).getId(), accounts.get(op.to()).getId(),
                    op.amount(), CURRENCY);
            return true;
        } catch (BusinessRuleException rejected) {
            return false;
        }
    }

    LedgerHarness applyAll(List<Op> ops) {
        ops.forEach(this::apply);
        return this;
    }

    List<Account> accounts() {
        return accounts;
    }

    List<LedgerEntry> entries() {
        return List.copyOf(savedEntries);
    }

    BigDecimal initialBalanceOf(Account account) {
        return initialBalances.get(account.getId());
    }

    BigDecimal totalBalance() {
        return accounts.stream().map(Account::getBalance).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    BigDecimal totalInitialBalance() {
        return initialBalances.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    List<BigDecimal> balances() {
        return accounts.stream().map(Account::getBalance).toList();
    }
}
