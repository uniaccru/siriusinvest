package ru.bank.integration;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import ru.bank.account.Account;
import ru.bank.account.AccountRepository;
import ru.bank.account.AccountType;
import ru.bank.support.TestProps;
import ru.bank.user.Role;
import ru.bank.user.User;
import ru.bank.user.UserRepository;

@SpringBootTest
abstract class PostgresIntegrationSupport {

    static final String DATABASE = "bank";
    static final String OWNER_USER = "bank_owner";
    static final String OWNER_PASSWORD = "owner-secret";
    static final String APP_USER = "bank_app";
    static final String APP_PASSWORD = "app-secret";
    static final String REPORT_USER = "bank_report";
    static final String REPORT_PASSWORD = "report-secret";

    private static final Path INIT_ROLES_SCRIPT = Path.of("docker/postgres/init-roles.sh").toAbsolutePath();

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withEnv("BANK_OWNER_PASSWORD", OWNER_PASSWORD)
            .withEnv("BANK_APP_PASSWORD", APP_PASSWORD)
            .withEnv("BANK_REPORT_PASSWORD", REPORT_PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath(INIT_ROLES_SCRIPT, 0755),
                    "/docker-entrypoint-initdb.d/init-roles.sh");

    static {
        POSTGRES.start();
    }

    @Autowired
    protected UserRepository users;

    @Autowired
    protected AccountRepository accounts;

    @Autowired
    protected JdbcTemplate jdbc;

    @DynamicPropertySource
    static void configureDatabaseAndSecrets(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PostgresIntegrationSupport::jdbcUrl);
        registry.add("spring.datasource.username", () -> APP_USER);
        registry.add("spring.datasource.password", () -> APP_PASSWORD);
        registry.add("spring.datasource.hikari.connection-init-sql",
                () -> "SET lock_timeout = '15s'; SET statement_timeout = '30s'");
        registry.add("spring.liquibase.url", PostgresIntegrationSupport::jdbcUrl);
        registry.add("spring.liquibase.user", () -> OWNER_USER);
        registry.add("spring.liquibase.password", () -> OWNER_PASSWORD);
        registry.add("app.security.jwt-secret", () -> TestProps.JWT_SECRET);
        registry.add("app.security.encryption-key", () -> TestProps.ENCRYPTION_KEY);
        registry.add("app.security.otp-pepper", () -> TestProps.OTP_PEPPER);
        registry.add("app.risk.velocity-challenge-count", () -> "100000");
        registry.add("app.risk.velocity-deny-count", () -> "200000");
    }

    static String jdbcUrl() {
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), DATABASE);
    }

    static JdbcTemplate jdbcAs(String user, String password) {
        return new JdbcTemplate(new DriverManagerDataSource(jdbcUrl(), user, password));
    }

    static void executeAs(String user, String password, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(jdbcUrl(), user, password);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    protected User createUser() {
        String username = "user-" + UUID.randomUUID().toString().substring(0, 8);
        return users.saveAndFlush(new User(username, "password-hash", Role.CUSTOMER, "Test User", "hmac-secret", Instant.now()));
    }

    protected Account createAccount(User owner, String balance) {
        String number = "999" + ThreadLocalRandom.current().nextLong(10_000_000_000_000_000L, 99_999_999_999_999_999L);
        Account account = new Account(number, owner.getId(), AccountType.CUSTOMER, "RUB",
                new BigDecimal("1000000.00"), new BigDecimal("10000000.00"), Instant.now());
        account.credit(new BigDecimal(balance));
        return accounts.saveAndFlush(account);
    }

    protected BigDecimal balanceOf(Account account) {
        return accounts.findById(account.getId()).orElseThrow().getBalance();
    }
}
