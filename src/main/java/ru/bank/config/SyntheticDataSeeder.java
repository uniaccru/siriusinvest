package ru.bank.config;

import jakarta.persistence.EntityManager;
import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.bank.account.Account;
import ru.bank.account.AccountRepository;
import ru.bank.account.AccountType;
import ru.bank.common.Crypto;
import ru.bank.ledger.SyntheticLedgerService;
import ru.bank.transfer.Transfer;
import ru.bank.transfer.TransferRepository;
import ru.bank.user.Role;
import ru.bank.user.User;
import ru.bank.user.UserRepository;

@Slf4j
@Component
@Profile("synthetic & !dev")
public class SyntheticDataSeeder implements ApplicationRunner {
    private static final BigDecimal LIMIT = new BigDecimal("1000000.00");
    private final UserRepository users;
    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final SyntheticLedgerService ledger;
    private final PasswordEncoder passwords;
    private final Clock clock;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final TransactionTemplate tx;
    private final SecureRandom secure = new SecureRandom();
    private final boolean enabled;
    private final int clients, accountCount;
    private final long seed;
    private final String credentialsPath, historyStart;
    private long started;

    record PreparedUser(String username, String passwordHash, String hmac, Instant createdAt) {}
    record Owner(UUID id, Instant createdAt) {}
    record ScenarioDates(Instant user, Instant account, Instant funding) {}

    public SyntheticDataSeeder(UserRepository users, AccountRepository accounts, TransferRepository transfers,
            SyntheticLedgerService ledger, PasswordEncoder passwords, Clock clock, JdbcTemplate jdbc,
            EntityManager entityManager, PlatformTransactionManager manager,
            @Value("${app.synthetic.enabled:false}") boolean enabled,
            @Value("${app.synthetic.clients:100}") int clients,
            @Value("${app.synthetic.accounts:150}") int accountCount,
            @Value("${app.synthetic.seed:42}") long seed,
            @Value("${app.synthetic.credentials-path:}") String credentialsPath,
            @Value("${app.synthetic.history-start:}") String historyStart) {
        this.users = users; this.accounts = accounts; this.transfers = transfers; this.ledger = ledger;
        this.passwords = passwords; this.clock = clock; this.jdbc = jdbc; this.entityManager = entityManager;
        this.tx = new TransactionTemplate(manager); this.enabled = enabled; this.clients = clients;
        this.accountCount = accountCount; this.seed = seed; this.credentialsPath = credentialsPath;
        this.historyStart = historyStart;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (!enabled) return;
        started = System.nanoTime();
        if (clients < 1 || accountCount < clients || clients > 100000 || accountCount > 200000
                || credentialsPath.isBlank() || !Path.of(credentialsPath).isAbsolute()
                || !historyStart.endsWith("Z")) {
            throw new IllegalArgumentException("Invalid synthetic counts, path or UTC history-start");
        }
        Instant start = Instant.parse(historyStart);
        if (start.isAfter(Instant.now(clock))) throw new IllegalArgumentException("history-start must not be in the future");
        String db = jdbc.queryForObject("select current_database()", String.class);
        if (db == null || !db.endsWith("_synthetic")) throw new IllegalStateException("Synthetic database required");
        // Fast preflight; repeated under transaction/advisory lock before any database write.
        requireEmpty();
        Path path = Path.of(credentialsPath);
        boolean created = false, transactionStarted = false;
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            created = true;
            Random random = new Random(seed);
            List<PreparedUser> prepared = new ArrayList<>(clients);
            String systemHash = passwords.encode(secret());
            String systemHmac = secret();
            try (BufferedWriter out = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.WRITE)) {
                out.write("username\tpassword\thmac_secret\n");
                for (int i = 0; i < clients; i++) {
                    String username = String.format(Locale.ROOT, "synthetic_%06d", i + 1);
                    String password = secret(), hmac = secret();
                    Instant createdAt = userDate(random, start);
                    prepared.add(new PreparedUser(username, passwords.encode(password), hmac, createdAt));
                    out.write(username + "\t" + password + "\t" + hmac + "\n");
                    progress("prepare", i + 1, 0, 0, false);
                }
            }
            transactionStarted = true;
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("select pg_advisory_xact_lock(7270002)", Object.class);
                requireEmpty();
                seed(prepared, systemHash, systemHmac, start, random);
            });
            progress("committed", clients, accountCount, accountCount, true);
        } catch (Exception e) {
            if (created && !transactionStarted) Files.deleteIfExists(path);
            if (transactionStarted) log.warn("Synthetic transaction failed or commit outcome unknown; preserve credential file and inspect database before retry");
            throw e;
        }
    }

    private void requireEmpty() {
        if (users.count() != 0 || accounts.count() != 0 || transfers.count() != 0)
            throw new IllegalStateException("Synthetic seed requires an empty database");
    }
    private String secret() {
        byte[] bytes = new byte[32]; secure.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    static Instant userDate(Random random, Instant start) {
        Instant yearStart = start.atOffset(ZoneOffset.UTC).minusYears(1).toInstant();
        long available = Duration.between(yearStart, start).getSeconds();
        return yearStart.plusSeconds(random.nextLong(available - 2));
    }
    static ScenarioDates accountDates(Random random, Instant start, Instant user) {
        Instant funding = start.minusSeconds(1);
        long available = Duration.between(user, funding).getSeconds();
        Instant account = user.plusSeconds(random.nextLong(available));
        return new ScenarioDates(user, account, funding);
    }
    private void seed(List<PreparedUser> prepared, String systemHash, String systemHmac, Instant start, Random random) {
        Instant systemAt = start.atOffset(ZoneOffset.UTC).minusYears(1).toInstant().minusSeconds(1);
        User system = users.save(new User("synthetic_system", systemHash, Role.SYSTEM, "Synthetic System", systemHmac, systemAt));
        UUID systemId = system.getId();
        Account cash = accounts.save(new Account("30100000000000000000", systemId, AccountType.SYSTEM,
                "RUB", LIMIT, LIMIT, systemAt));
        List<Owner> owners = new ArrayList<>(clients);
        for (int i = 0; i < prepared.size(); i++) {
            PreparedUser p = prepared.get(i);
            User user = users.save(new User(p.username(), p.passwordHash(), Role.CUSTOMER,
                    "Synthetic Client " + (i + 1), p.hmac(), p.createdAt()));
            owners.add(new Owner(user.getId(), p.createdAt()));
            if ((i + 1) % 100 == 0) flushAndClear();
            progress("users", i + 1, 0, 0, false);
        }
        for (int i = 0; i < accountCount; i++) {
            Owner owner = owners.get(i % clients);
            ScenarioDates dates = accountDates(random, start, owner.createdAt());
            String number = String.format(Locale.ROOT, "40817%015d", i + 1);
            Account target = accounts.save(new Account(number, owner.id(), AccountType.CUSTOMER,
                    "RUB", LIMIT, LIMIT.multiply(BigDecimal.valueOf(2)), dates.account()));
            BigDecimal amount = BigDecimal.valueOf(10000L + random.nextInt(90001)).setScale(2);
            Transfer t = transfers.save(Transfer.create("seed-" + number, Crypto.sha256Hex("seed|" + number),
                    systemId, cash, target, amount, "RUB", dates.funding()));
            ledger.post(t.getId(), cash.getId(), target.getId(), amount, "RUB", dates.funding());
            t.complete(dates.funding());
            if ((i + 1) % 100 == 0) flushAndClear();
            progress("funding", clients, i + 1, i + 1, false);
        }
        entityManager.flush();
    }
    private void flushAndClear() { entityManager.flush(); entityManager.clear(); }
    private void progress(String stage, int userCount, int accountCountDone, int funded, boolean committed) {
        int done = stage.equals("prepare") ? userCount : stage.equals("users") ? userCount : funded;
        int total = stage.equals("prepare") || stage.equals("users") ? clients : accountCount;
        if (!committed && done % 100 != 0 && done != total) return;
        log.info("synthetic stage={} users={} accounts={} funded={} stagePercent={} elapsedMs={} committed={}",
                stage, userCount, accountCountDone, funded, 100L * done / total,
                (System.nanoTime() - started) / 1_000_000, committed);
    }
}
