# Day 5: Bank webhooks that arrive late, twice, or out of order

`git checkout day-5` to see the code as it was for this lesson.

## The problem

You send ₦1,500 to a friend at another bank. Your app can't finish that transfer itself: the other bank has to confirm it. So the money leaves your balance, the transfer sits at PROCESSING, and you wait.

The bank answers later by calling your server, which is a **webhook**. That's where it gets messy:

- **Twice.** The bank didn't hear back in time, so it sent the same "FAILED" again. Do you refund twice?
- **Out of order.** "SUCCESSFUL" arrives, then a stale "FAILED". Do you refund money that already left?
- **Too early.** The webhook arrives before your own database has saved the transfer.
- **Forged.** Your webhook URL is public. Anyone can POST "FAILED" to it.
- **Broken.** Your database blips while you process it. Is the event lost?

## The idea: write it down first, process it later

```
bank ──POST──► /webhooks/bank ──► check signature ──► INSERT into webhook_events ──► 202
                                                            │
                         WebhookProcessor (every 500ms) ◄───┘
                                  │
                  state machine says yes ──► PROCESSED (refund if FAILED)
                  state machine says no  ──► IGNORED  (out of order, recorded)
                  something broke        ──► retry in 1s, 2s, 4s, 8s ...
                  still broken after 5   ──► DEAD     (dead-letter queue, a human looks)
```

Two separate steps, on purpose:

1. **The inbox** ([`WebhookInbox.java`](../src/main/java/dev/gbolagade/payments/WebhookInbox.java)) only checks and stores. It answers the bank in milliseconds, so a slow database never makes the bank retry.
2. **The processor** ([`WebhookProcessor.java`](../src/main/java/dev/gbolagade/payments/WebhookProcessor.java)) does the real work, and can fail and retry without losing anything, because the event is already saved.

## The tricks

**1. Is it really the bank?** The bank signs the raw body with a shared secret (HMAC-SHA256) and puts it in `X-Bank-Signature`. We compute the same thing and compare in constant time (`MessageDigest.isEqual`). Wrong signature → `403`, and nothing is stored.

**2. The same event twice changes nothing:**

```sql
INSERT INTO webhook_events (event_id, ...) VALUES (?, ...) ON CONFLICT (event_id) DO NOTHING
```

The bank's `eventId` is the primary key. 50 copies at once → 1 row, 49 get `200 duplicate`.

**3. Events that make no sense are ignored, not applied.** We reuse the Day 4 state machine. A payout can only go `PROCESSING → SUCCESSFUL` or `PROCESSING → FAILED`. A "FAILED" for a transfer that is already SUCCESSFUL fails the guarded `UPDATE`, so the event is marked `IGNORED` with the reason. Retrying would never change that answer, so we don't.

**4. Temporary failures retry with backoff.** "Transfer not found yet" or a database error → try again after 1s, then 2s, 4s, 8s. Each retry waits longer so we don't hammer a system that's already struggling.

**5. The dead-letter queue.** After 5 attempts the event is parked as `DEAD`. `GET /webhooks/dead` lists them; after fixing the cause, `POST /webhooks/{eventId}/replay` puts one back in the queue. No event is ever silently dropped.

**6. Many workers, no double processing.** The processor claims an event with

```sql
SELECT ... FROM webhook_events WHERE state = 'RECEIVED' AND next_attempt_at <= now()
ORDER BY received_at LIMIT 1 FOR UPDATE SKIP LOCKED
```

`SKIP LOCKED` means a second worker skips a row the first is holding instead of waiting for it. You can run ten app instances and each event is still handled once.

**7. A savepoint, so a failure can still be recorded.** Applying an event runs inside a nested transaction (`PROPAGATION_NESTED`). If it throws, only its changes roll back, and the outer transaction still saves "attempt 3 failed, retry at 10:42:07".

## Where the money sits while it waits

[`PayoutService.java`](../src/main/java/dev/gbolagade/payments/PayoutService.java): a payout debits the sender and credits a `bank_settlement` account, in one transaction with both ledger entries. If the bank says FAILED, the processor moves it back. If it says SUCCESSFUL, the money stays out. Checking that `bank_settlement` matches what the bank actually settled is reconciliation, which is Day 6.

## The files

| File | What it does |
|---|---|
| [`V4__bank_payouts_and_webhooks.sql`](../src/main/resources/db/migration/V4__bank_payouts_and_webhooks.sql) | `bank_settlement` account, `webhook_events` inbox table |
| [`PayoutService.java`](../src/main/java/dev/gbolagade/payments/PayoutService.java) | `POST /payouts`: hold the money, mark PROCESSING |
| [`WebhookInbox.java`](../src/main/java/dev/gbolagade/payments/WebhookInbox.java) | Verify signature, store once, dead-letter list and replay |
| [`WebhookProcessor.java`](../src/main/java/dev/gbolagade/payments/WebhookProcessor.java) | Apply events: processed, ignored, retried or dead |
| [`WebhookController.java`](../src/main/java/dev/gbolagade/payments/WebhookController.java) | The HTTP endpoints |
| [`BankWebhookTest.java`](../src/test/java/dev/gbolagade/payments/BankWebhookTest.java) | Every scenario above, against a real Postgres |

## Try it

```bash
# 1. Send NGN 1,500 to another bank. Copy the "id".
curl -s -X POST localhost:8080/payouts -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: day5-demo' \
  -d '{"fromAccount":"ada","bankAccount":"0123456789","amount":150000}'

# 2. Pretend to be the bank: sign the body with the dev secret.
BODY='{"eventId":"evt-1","transferId":"<id>","status":"FAILED"}'
SIG=$(printf '%s' "$BODY" | openssl dgst -sha256 -hmac 'dev-secret-change-me' | sed 's/^.* //')
curl -i -X POST localhost:8080/webhooks/bank -H 'Content-Type: application/json' \
  -H "X-Bank-Signature: $SIG" -d "$BODY"          # 202 accepted
curl -i -X POST localhost:8080/webhooks/bank -H 'Content-Type: application/json' \
  -H "X-Bank-Signature: $SIG" -d "$BODY"          # 200 duplicate

# 3. Ada is refunded once, and the history shows every step.
curl -s localhost:8080/transfers/<id>

# 4. Anything stuck?
curl -s localhost:8080/webhooks/dead
```

## What the tests prove

`mvn test -Dtest=BankWebhookTest`

- The same FAILED webhook 50 times at the same instant → 1 accepted, 49 duplicates, the sender refunded **once**.
- SUCCESSFUL then a stale FAILED → the second is IGNORED, the transfer stays SUCCESSFUL, no refund.
- A forged signature → `403`, nothing stored.
- A webhook that arrives before its transfer → retried until the transfer exists, then applied.
- A webhook that never fits → DEAD after max attempts, listed in the dead-letter queue, and replayable after the fix.
- The same payout request 20 times with one Idempotency-Key → one payout, money moves once.

26 tests in total, all passing.

## Exercises

1. Remove `SKIP LOCKED` and start two processors (two app instances). What changes? Is anything processed twice?
2. Banks often send a timestamp with the signature. Add one, and reject webhooks older than 5 minutes. What attack does that stop?
3. Add jitter to the backoff (a random extra 0–20%). Why does it matter when 10,000 webhooks fail at the same moment?
4. Day 6 preview: at the end of the day the bank sends a file of everything it settled. How would you prove `bank_settlement` matches it to the kobo?
