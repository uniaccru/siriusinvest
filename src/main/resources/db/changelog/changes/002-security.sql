--liquibase formatted sql

--changeset bank:010-append-only splitStatements:false
-- Защита в глубину: даже владелец схемы не может изменить или удалить проводки и журнал аудита.
CREATE OR REPLACE FUNCTION prevent_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'Table % is append-only', TG_TABLE_NAME USING ERRCODE = '42501';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_append_only BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION prevent_mutation();
CREATE TRIGGER trg_ledger_no_truncate BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION prevent_mutation();
CREATE TRIGGER trg_audit_append_only BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION prevent_mutation();
CREATE TRIGGER trg_audit_no_truncate BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION prevent_mutation();

--changeset bank:011-grants
-- Принцип наименьших привилегий для рантайм-роли приложения
GRANT SELECT, INSERT ON users TO bank_app;
GRANT SELECT, INSERT, UPDATE ON accounts, transfers TO bank_app;
GRANT SELECT, INSERT ON ledger_entries, audit_log, outbox_event TO bank_app;
GRANT UPDATE (processed, processed_at) ON outbox_event TO bank_app;
GRANT SELECT, INSERT, DELETE ON request_nonce TO bank_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO bank_app;

-- Роль только для чтения (отчётность, сверки). Не используется приложением.
GRANT SELECT ON accounts, transfers, ledger_entries, audit_log TO bank_report;
