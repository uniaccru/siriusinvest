package ru.bank.ledger;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.common.BusinessRuleException;

/**
 * Двойная запись. Единственное место, где меняются балансы.
 * Вызывается только внутри транзакции перевода (MANDATORY), поэтому блокировки счетов
 * и проводки фиксируются атомарно вместе со сменой статуса перевода.
 */
@Service
@RequiredArgsConstructor
public class LedgerService {

    private final AccountService accounts;
    private final LedgerEntryRepository entries;
    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public void post(UUID transferId, UUID fromId, UUID toId, BigDecimal amount, String currency) {
        postInternal(transferId, fromId, toId, amount, currency, Instant.now(clock), LocalDate.now(clock));
    }

    void postAt(UUID transferId, UUID fromId, UUID toId, BigDecimal amount, String currency, Instant now) {
        postInternal(transferId, fromId, toId, amount, currency, now, LocalDate.ofInstant(now, ZoneOffset.UTC));
    }

    private void postInternal(UUID transferId, UUID fromId, UUID toId, BigDecimal amount, String currency,
                              Instant now, LocalDate day) {
        // 1. Блокировка обоих счетов в детерминированном порядке (ORDER BY id)
        Map<UUID, Account> locked = accounts.lockForUpdate(List.of(fromId, toId)).stream()
                .collect(Collectors.toMap(Account::getId, Function.identity()));
        Account from = locked.get(fromId);
        Account to = locked.get(toId);
        if (from == null || to == null) {
            throw new BusinessRuleException("ACCOUNT_NOT_FOUND", "Account not found");
        }

        // 2. Проверки уже под блокировкой: состояние счёта не может измениться до конца транзакции
        if (!from.isActive() || !to.isActive()) {
            throw new BusinessRuleException("ACCOUNT_NOT_ACTIVE", "Account is not active");
        }
        if (!from.getCurrency().equals(currency) || !to.getCurrency().equals(currency)) {
            throw new BusinessRuleException("CURRENCY_MISMATCH", "Currency mismatch");
        }
        if (!from.allowsNegativeBalance()) {
            if (amount.compareTo(from.getPerTransferLimit()) > 0) {
                throw new BusinessRuleException("PER_TRANSFER_LIMIT_EXCEEDED", "Per-transfer limit exceeded");
            }
            Instant startOfDay = day.atStartOfDay(ZoneOffset.UTC).toInstant();
            BigDecimal spentToday = entries.sumSince(from.getId(), Direction.DEBIT, startOfDay);
            if (spentToday.add(amount).compareTo(from.getDailyLimit()) > 0) {
                throw new BusinessRuleException("DAILY_LIMIT_EXCEEDED", "Daily limit exceeded");
            }
            if (from.getBalance().compareTo(amount) < 0) {
                throw new BusinessRuleException("INSUFFICIENT_FUNDS", "Insufficient funds");
            }
        }

        // 3. Проводки + обновление остатков
        from.debit(amount);
        to.credit(amount);
        entries.save(new LedgerEntry(transferId, from.getId(), Direction.DEBIT, amount, from.getBalance(), now));
        entries.save(new LedgerEntry(transferId, to.getId(), Direction.CREDIT, amount, to.getBalance(), now));
    }
}
