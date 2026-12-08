-- Money is stored in kobo (minor units) as BIGINT. Never floats.

CREATE TABLE accounts (
    id          TEXT PRIMARY KEY,
    currency    CHAR(3)     NOT NULL DEFAULT 'NGN',
    balance     BIGINT      NOT NULL CHECK (balance >= 0),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE transfers (
    id              UUID PRIMARY KEY,
    from_account    TEXT        NOT NULL REFERENCES accounts(id),
    to_account      TEXT        NOT NULL REFERENCES accounts(id),
    amount          BIGINT      NOT NULL CHECK (amount > 0),
    currency        CHAR(3)     NOT NULL,
    idempotency_key TEXT        NOT NULL UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Double-entry: every transfer writes one debit and one credit.
CREATE TABLE ledger_entries (
    id          BIGSERIAL PRIMARY KEY,
    transfer_id UUID        NOT NULL REFERENCES transfers(id),
    account_id  TEXT        NOT NULL REFERENCES accounts(id),
    direction   TEXT        NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount      BIGINT      NOT NULL CHECK (amount > 0),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One row per Idempotency-Key. The stored response is replayed on retries.
CREATE TABLE idempotency_keys (
    key             TEXT PRIMARY KEY,
    request_hash    TEXT        NOT NULL,
    response_status INT,
    response_body   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
