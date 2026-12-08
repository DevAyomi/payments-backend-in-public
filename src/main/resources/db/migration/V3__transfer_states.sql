-- Day 4: a transfer has a lifecycle, not just "done".
--
--   PENDING ──► PROCESSING ──► SUCCESSFUL ──► REVERSED
--      │             │
--      └─────────────┴──────► FAILED
--
-- FAILED and REVERSED are final. The allowed moves live in TransferStatus.java;
-- the CHECK below only stops values that don't exist.

ALTER TABLE transfers
    ADD COLUMN status     TEXT        NOT NULL DEFAULT 'SUCCESSFUL'
        CHECK (status IN ('PENDING', 'PROCESSING', 'SUCCESSFUL', 'FAILED', 'REVERSED')),
    ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

-- Every status change is recorded, so support can answer "what happened to my money?"
CREATE TABLE transfer_events (
    id          BIGSERIAL PRIMARY KEY,
    transfer_id UUID        NOT NULL REFERENCES transfers(id),
    from_status TEXT,                 -- NULL when the transfer is created
    to_status   TEXT        NOT NULL,
    reason      TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX transfer_events_transfer_id_idx ON transfer_events (transfer_id, id);

-- Transfers made before Day 4 completed immediately; give them a history too.
INSERT INTO transfer_events (transfer_id, from_status, to_status, reason)
SELECT id, NULL, 'SUCCESSFUL', 'created (before Day 4)' FROM transfers;
