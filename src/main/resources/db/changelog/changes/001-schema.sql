--liquibase formatted sql

--changeset bank:001-users
CREATE TABLE users (
    id            uuid PRIMARY KEY,
    username      varchar(64)  NOT NULL UNIQUE,
    password_hash varchar(100) NOT NULL,
    role          varchar(16)  NOT NULL CHECK (role IN ('CUSTOMER', 'ADMIN', 'SYSTEM')),
    full_name     text         NOT NULL,   -- шифруется на уровне приложения (AES-GCM)
    hmac_secret   text         NOT NULL,   -- шифруется на уровне приложения (AES-GCM)
    created_at    timestamptz  NOT NULL
);

--changeset bank:002-accounts
CREATE TABLE accounts (
    id                 uuid PRIMARY KEY,
    number             varchar(20)    NOT NULL UNIQUE,
    owner_id           uuid           NOT NULL REFERENCES users (id),
    type               varchar(16)    NOT NULL CHECK (type IN ('CUSTOMER', 'SYSTEM')),
    currency           varchar(3)     NOT NULL,
    balance            numeric(19, 2) NOT NULL DEFAULT 0,
    status             varchar(16)    NOT NULL CHECK (status IN ('ACTIVE', 'BLOCKED', 'CLOSED')),
    per_transfer_limit numeric(19, 2) NOT NULL,
    daily_limit        numeric(19, 2) NOT NULL,
    created_at         timestamptz    NOT NULL,
    CONSTRAINT ck_balance_non_negative CHECK (type = 'SYSTEM' OR balance >= 0)
);
CREATE INDEX ix_accounts_owner ON accounts (owner_id);

--changeset bank:003-transfers
CREATE TABLE transfers (
    id                  uuid PRIMARY KEY,
    idempotency_key     varchar(64)    NOT NULL,
    request_hash        varchar(64)    NOT NULL,
    initiator_id        uuid           NOT NULL REFERENCES users (id),
    from_account_id     uuid           NOT NULL REFERENCES accounts (id),
    to_account_id       uuid           NOT NULL REFERENCES accounts (id),
    from_account_number varchar(20)    NOT NULL,
    to_account_number   varchar(20)    NOT NULL,
    amount              numeric(19, 2) NOT NULL CHECK (amount > 0),
    currency            varchar(3)     NOT NULL,
    status              varchar(16)    NOT NULL
        CHECK (status IN ('CREATED', 'CHALLENGED', 'COMPLETED', 'REJECTED', 'FAILED', 'EXPIRED')),
    risk_decision       varchar(16),
    risk_reasons        varchar(512),
    ml_score            double precision,
    otp_hash            varchar(64),
    otp_expires_at      timestamptz,
    otp_attempts        integer        NOT NULL DEFAULT 0,
    failure_reason      varchar(64),
    created_at          timestamptz    NOT NULL,
    updated_at          timestamptz    NOT NULL,
    completed_at        timestamptz,
    CONSTRAINT uq_transfer_idempotency UNIQUE (initiator_id, idempotency_key),
    CONSTRAINT ck_transfer_distinct_accounts CHECK (from_account_id <> to_account_id)
);
CREATE INDEX ix_transfers_from_created ON transfers (from_account_id, created_at DESC);
CREATE INDEX ix_transfers_known_payee ON transfers (initiator_id, to_account_id) WHERE status = 'COMPLETED';

--changeset bank:004-ledger
CREATE TABLE ledger_entries (
    id            bigserial PRIMARY KEY,
    transfer_id   uuid           NOT NULL REFERENCES transfers (id),
    account_id    uuid           NOT NULL REFERENCES accounts (id),
    direction     varchar(6)     NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount        numeric(19, 2) NOT NULL CHECK (amount > 0),
    balance_after numeric(19, 2) NOT NULL,
    created_at    timestamptz    NOT NULL,
    -- одна дебетовая и одна кредитовая проводка на перевод: последний рубеж против двойного проведения
    CONSTRAINT uq_ledger_transfer_direction UNIQUE (transfer_id, direction)
);
CREATE INDEX ix_ledger_account_created ON ledger_entries (account_id, created_at DESC);

--changeset bank:005-outbox
CREATE TABLE outbox_event (
    id           bigserial PRIMARY KEY,
    event_id     uuid         NOT NULL UNIQUE,
    event_type   varchar(64)  NOT NULL,
    actor        varchar(64),
    subject      varchar(64),
    payload      text         NOT NULL,
    occurred_at  timestamptz  NOT NULL,
    processed    boolean      NOT NULL DEFAULT false,
    processed_at timestamptz
);
CREATE INDEX ix_outbox_pending ON outbox_event (id) WHERE processed = false;

--changeset bank:006-audit-log
CREATE TABLE audit_log (
    id          bigserial PRIMARY KEY,
    event_id    uuid         NOT NULL UNIQUE,
    occurred_at timestamptz  NOT NULL,
    event_type  varchar(64)  NOT NULL,
    actor       varchar(64),
    subject     varchar(64),
    payload     text         NOT NULL,
    prev_hash   varchar(64)  NOT NULL,
    hash        varchar(64)  NOT NULL
);

--changeset bank:007-request-nonce
CREATE TABLE request_nonce (
    user_id    uuid        NOT NULL,
    nonce      varchar(64) NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, nonce)
);
CREATE INDEX ix_nonce_created ON request_nonce (created_at);
