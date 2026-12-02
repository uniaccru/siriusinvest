--liquibase formatted sql

--changeset bank:020-recipient-history
CREATE INDEX idx_transfers_recipient_completed
    ON transfers (from_account_id, to_account_id, completed_at)
    WHERE status = 'COMPLETED';
