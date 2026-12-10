-- Day 6: end-of-day reconciliation.
--
-- Every night the bank sends a settlement report: every payout it received that day,
-- and what happened to it. We check every line against our own records, to the kobo.
-- Anything that doesn't agree is a "break". It's fixed automatically only when that is
-- safe; otherwise it waits for a person, with the reason written down.

-- One row per report. The same file uploaded twice is a no-op: file_sha256 is unique.
CREATE TABLE settlement_reports (
    id            BIGSERIAL PRIMARY KEY,
    business_date DATE        NOT NULL,
    file_sha256   TEXT        NOT NULL UNIQUE,
    line_count    INT         NOT NULL,
    matched       INT         NOT NULL DEFAULT 0,
    auto_fixed    INT         NOT NULL DEFAULT 0,
    needs_review  INT         NOT NULL DEFAULT 0,
    bank_total    BIGINT      NOT NULL DEFAULT 0,  -- kobo the bank says it paid out
    our_total     BIGINT      NOT NULL DEFAULT 0,  -- kobo our records say was paid out
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The report itself, one row per line, exactly as the bank sent it.
-- No foreign key to transfers on purpose: the bank can list a payout we know nothing about.
CREATE TABLE settlement_lines (
    report_id BIGINT NOT NULL REFERENCES settlement_reports(id),
    line_no   INT    NOT NULL,
    reference UUID   NOT NULL,   -- our transfer id, which we sent to the bank with the payout
    amount    BIGINT NOT NULL CHECK (amount > 0),
    status    TEXT   NOT NULL CHECK (status IN ('SUCCESSFUL', 'FAILED')),
    PRIMARY KEY (report_id, line_no)
);

-- Every difference we found, and what we did about it.
CREATE TABLE reconciliation_breaks (
    id          BIGSERIAL PRIMARY KEY,
    report_id   BIGINT      NOT NULL REFERENCES settlement_reports(id),
    transfer_id UUID        NOT NULL,
    type        TEXT        NOT NULL CHECK (type IN ('STUCK_PROCESSING', 'STATUS_MISMATCH', 'AMOUNT_MISMATCH',
                                                     'MISSING_AT_BANK', 'UNKNOWN_TO_US', 'DUPLICATE_LINE')),
    action      TEXT        NOT NULL CHECK (action IN ('AUTO_FIXED', 'NEEDS_REVIEW')),
    our_amount  BIGINT,
    bank_amount BIGINT,
    our_status  TEXT,
    bank_status TEXT,
    note        TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX reconciliation_breaks_report_idx ON reconciliation_breaks (report_id, id);

-- Finding one day's payouts without reading every transfer.
CREATE INDEX transfers_payouts_created_at_idx ON transfers (created_at) WHERE bank_account IS NOT NULL;
