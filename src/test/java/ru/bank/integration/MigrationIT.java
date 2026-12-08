package ru.bank.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.bank.account.Account;

class MigrationIT extends PostgresIntegrationSupport {

    private final JdbcTemplate owner = jdbcAs(OWNER_USER, OWNER_PASSWORD);

    private long count(String sql, Object... args) {
        return owner.queryForObject(sql, Long.class, args);
    }

    @Test
    void everyChangesetWasExecutedSuccessfully() {
        assertThat(count("select count(*) from databasechangelog")).isPositive();
        assertThat(count("select count(*) from databasechangelog where exectype <> 'EXECUTED'")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"users", "accounts", "transfers", "ledger_entries", "outbox_event", "audit_log", "request_nonce"})
    void expectedTableExists(String table) {
        assertThat(count("select count(*) from information_schema.tables where table_schema = 'public' and table_name = ?", table))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ck_balance_non_negative", "uq_transfer_idempotency", "ck_transfer_distinct_accounts",
            "uq_ledger_transfer_direction"})
    void expectedConstraintExists(String constraint) {
        assertThat(count("select count(*) from pg_constraint where conname = ?", constraint)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ix_accounts_owner", "ix_transfers_known_payee", "ix_outbox_pending", "idx_transfers_recipient_completed"})
    void expectedIndexExists(String index) {
        assertThat(count("select count(*) from pg_indexes where schemaname = 'public' and indexname = ?", index)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"trg_ledger_append_only", "trg_ledger_no_truncate", "trg_audit_append_only", "trg_audit_no_truncate"})
    void expectedAppendOnlyTriggerExists(String trigger) {
        assertThat(count("select count(*) from pg_trigger where tgname = ?", trigger)).isEqualTo(1);
    }

    @Test
    void databaseItselfRefusesANegativeBalanceOnACustomerAccount() {
        Account account = createAccount(createUser(), "10.00");

        assertThatThrownBy(() -> owner.update("update accounts set balance = -0.01 where id = ?", account.getId()))
                .rootCause()
                .isInstanceOfSatisfying(PSQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23514"));
    }
}
