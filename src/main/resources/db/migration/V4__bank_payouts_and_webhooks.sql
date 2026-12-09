-- Day 5: money that leaves for another bank, and the bank's notifications about it.

-- Money that has left the sender but that the bank hasn't confirmed yet sits here.
INSERT INTO accounts (id, balance) VALUES ('bank_settlement', 0)
ON CONFLICT (id) DO NOTHING;

-- Where a payout is going (NULL for internal transfers).
ALTER TABLE transfers ADD COLUMN bank_account TEXT;

-- Inbox for bank webhooks. One row per event the bank sends.
-- event_id is the bank's id for the notification, so a resend of the same event is a no-op.
-- transfer_id has no foreign key on purpose: a webhook can arrive before we know about the transfer.
CREATE TABLE webhook_events (
    event_id        TEXT PRIMARY KEY,
    transfer_id     UUID        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('SUCCESSFUL', 'FAILED')),
    payload         TEXT        NOT NULL,
    state           TEXT        NOT NULL DEFAULT 'RECEIVED'
                                CHECK (state IN ('RECEIVED', 'PROCESSED', 'IGNORED', 'DEAD')),
    attempts        INT         NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error      TEXT,
    received_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    processed_at    TIMESTAMPTZ
);

-- The worker only ever looks for due, unprocessed events.
CREATE INDEX webhook_events_due ON webhook_events (next_attempt_at) WHERE state = 'RECEIVED';
