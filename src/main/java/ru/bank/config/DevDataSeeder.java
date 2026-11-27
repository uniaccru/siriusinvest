package ru.bank.config;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.bank.account.Account;
import ru.bank.account.AccountRepository;
import ru.bank.account.AccountType;
import ru.bank.common.Crypto;
import ru.bank.ledger.LedgerService;
import ru.bank.transfer.Transfer;
import ru.bank.transfer.TransferRepository;
import ru.bank.user.Role;
import ru.bank.user.User;
import ru.bank.user.UserRepository;

/**
 * Демо-данные ТОЛЬКО для профиля dev. Начальные остатки заводятся обычными проводками
 * с системного счёта, поэтому инвариант "сумма всех остатков = 0" соблюдается с первой секунды.
 * Dev-учётки: alice / bob (Passw0rd!), admin (Admin123!). HMAC-секреты: <login>-dev-hmac-secret.
 */
@Slf4j
@Profile("dev")
@Component
public class DevDataSeeder implements ApplicationRunner {

    private static final BigDecimal HUGE = new BigDecimal("999999999999.00");
    private static final BigDecimal DEPOSIT = new BigDecimal("500000.00");

    private final UserRepository users;
    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final LedgerService ledger;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final TransactionTemplate tx;

    public DevDataSeeder(UserRepository users, AccountRepository accounts, TransferRepository transfers,
                         LedgerService ledger, PasswordEncoder encoder, Clock clock,
                         PlatformTransactionManager txManager) {
        this.users = users;
        this.accounts = accounts;
        this.transfers = transfers;
        this.ledger = ledger;
        this.encoder = encoder;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.count() > 0) {
            return;
        }
        tx.executeWithoutResult(s -> seed());
        log.warn("Dev seed data created: users alice, bob, admin");
    }

    private void seed() {
        Instant now = Instant.now(clock);
        User system = users.save(new User("system", encoder.encode(java.util.UUID.randomUUID().toString()),
                Role.SYSTEM, "Bank System", "system-not-used-hmac-secret", now));
        User alice = users.save(new User("alice", encoder.encode("Passw0rd!"), Role.CUSTOMER,
                "Alice Example", "alice-dev-hmac-secret", now));
        User bob = users.save(new User("bob", encoder.encode("Passw0rd!"), Role.CUSTOMER,
                "Bob Example", "bob-dev-hmac-secret", now));
        users.save(new User("admin", encoder.encode("Admin123!"), Role.ADMIN,
                "Admin Example", "admin-dev-hmac-secret", now));

        Account cash = accounts.save(new Account("30102810000000000001", system.getId(), AccountType.SYSTEM,
                "RUB", HUGE, HUGE, now));
        Account a1 = accounts.save(customer("40817810000000000001", alice, now));
        Account a2 = accounts.save(customer("40817810000000000002", alice, now));
        Account b1 = accounts.save(customer("40817810000000000003", bob, now));

        for (Account target : new Account[] {a1, a2, b1}) {
            BigDecimal amount = DEPOSIT.setScale(2);
            Transfer t = transfers.saveAndFlush(Transfer.create("seed-" + target.getNumber(),
                    Crypto.sha256Hex("seed|" + target.getNumber()), system.getId(), cash, target, amount, "RUB", now));
            ledger.post(t.getId(), cash.getId(), target.getId(), amount, "RUB");
            t.complete(now);
        }
    }

    private Account customer(String number, User owner, Instant now) {
        return new Account(number, owner.getId(), AccountType.CUSTOMER, "RUB",
                new BigDecimal("1000000.00"), new BigDecimal("2000000.00"), now);
    }
}
