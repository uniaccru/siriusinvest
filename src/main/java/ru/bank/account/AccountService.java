package ru.bank.account;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.bank.common.NotFoundException;

@Service
@RequiredArgsConstructor
public class AccountService {

    private final AccountRepository accounts;

    @Transactional(readOnly = true)
    public Account getByNumber(String number) {
        return accounts.findByNumber(number)
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND", "Account not found"));
    }

    /** Счёт должен принадлежать пользователю. Чужой счёт неотличим от несуществующего (защита от перебора). */
    @Transactional(readOnly = true)
    public Account requireOwned(String number, UUID ownerId) {
        return accounts.findByNumber(number)
                .filter(a -> a.getOwnerId().equals(ownerId))
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND", "Account not found"));
    }

    @Transactional(readOnly = true)
    public List<Account> listOwned(UUID ownerId) {
        return accounts.findAllByOwnerId(ownerId);
    }

    /** Только внутри существующей транзакции: блокировка живёт до её конца. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Account> lockForUpdate(Collection<UUID> ids) {
        return accounts.lockAllByIdIn(ids);
    }
}
