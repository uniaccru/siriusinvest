package ru.bank.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseRolesIT extends PostgresIntegrationSupport {

    private static final String INSERT_AUDIT_ROW = "insert into audit_log (event_id, occurred_at, event_type, payload, prev_hash, hash) "
            + "values (gen_random_uuid(), now(), 'TEST', '{}', repeat('0', 64), repeat('1', 64))";
    private static final String PERMISSION_DENIED = "42501";

    @BeforeEach
    void ensureAnAuditRowExists() throws SQLException {
        executeAs(APP_USER, APP_PASSWORD, INSERT_AUDIT_ROW);
    }

    private static void assertDenied(String user, String password, String sql) {
        assertThatThrownBy(() -> executeAs(user, password, sql))
                .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(PERMISSION_DENIED));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "update audit_log set payload = 'tampered'",
            "delete from audit_log",
            "truncate audit_log",
            "update ledger_entries set amount = 1",
            "delete from ledger_entries",
            "truncate ledger_entries",
            "delete from accounts",
            "delete from transfers",
            "update users set role = 'ADMIN'",
            "update outbox_event set payload = 'tampered'",
            "create table evil (id int)",
            "drop table accounts",
            "alter table accounts add column extra int",
            "select * from databasechangelog"})
    void applicationRoleIsDeniedPrivilegedStatements(String sql) {
        assertDenied(APP_USER, APP_PASSWORD, sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select count(*) from users",
            "select count(*) from accounts",
            "select count(*) from ledger_entries",
            "select count(*) from audit_log",
            "update outbox_event set processed = true where id = -1",
            "delete from request_nonce where user_id = gen_random_uuid()"})
    void applicationRoleKeepsItsRuntimePrivileges(String sql) {
        assertThatCode(() -> executeAs(APP_USER, APP_PASSWORD, sql)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"accounts", "transfers", "ledger_entries", "audit_log"})
    void reportingRoleCanReadBusinessTables(String table) {
        assertThatCode(() -> executeAs(REPORT_USER, REPORT_PASSWORD, "select count(*) from " + table))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"users", "outbox_event", "request_nonce"})
    void reportingRoleCannotReadInternalTables(String table) {
        assertDenied(REPORT_USER, REPORT_PASSWORD, "select count(*) from " + table);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "update accounts set balance = 0",
            "delete from accounts",
            INSERT_AUDIT_ROW,
            "create table evil (id int)"})
    void reportingRoleCannotWrite(String sql) {
        assertDenied(REPORT_USER, REPORT_PASSWORD, sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "update audit_log set payload = 'tampered'",
            "delete from audit_log",
            "truncate audit_log",
            "truncate ledger_entries"})
    void schemaOwnerIsStoppedByTheAppendOnlyTriggers(String sql) {
        assertThatThrownBy(() -> executeAs(OWNER_USER, OWNER_PASSWORD, sql))
                .isInstanceOfSatisfying(SQLException.class, e -> {
                    assertThat(e.getSQLState()).isEqualTo(PERMISSION_DENIED);
                    assertThat(e.getMessage()).contains("append-only");
                });
    }

    @Test
    void auditRowInsertedByTheApplicationRoleIsReadableByTheReportingRole() throws SQLException {
        executeAs(APP_USER, APP_PASSWORD, INSERT_AUDIT_ROW);

        Long rows = jdbcAs(REPORT_USER, REPORT_PASSWORD).queryForObject("select count(*) from audit_log where event_type = 'TEST'", Long.class);

        assertThat(rows).isPositive();
    }
}
