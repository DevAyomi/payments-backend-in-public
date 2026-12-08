# Day 4: A transfer's life, and refunds that happen once

`git checkout day-4` to see the code as it was for this lesson.

## The problem

You sent ₦5,000 to the wrong account. Support agrees to reverse it. Two agents click "Reverse" at the same moment.

Did the money come back once, or twice?

A transfer isn't just "done" or "not done". It has a life, and some moves must never happen: paying out a transfer that failed, or refunding one twice.

## The idea: a state machine

```
PENDING ──► PROCESSING ──► SUCCESSFUL ──► REVERSED
   │             │
   └─────────────┴──────► FAILED
```

The allowed moves live in **one place**, an enum ([`TransferStatus.java`](../src/main/java/dev/gbolagade/payments/TransferStatus.java)):

```java
private static final Map<TransferStatus, Set<TransferStatus>> ALLOWED = Map.of(
        PENDING,    EnumSet.of(PROCESSING, FAILED),
        PROCESSING, EnumSet.of(SUCCESSFUL, FAILED),
        SUCCESSFUL, EnumSet.of(REVERSED),
        FAILED,     EnumSet.noneOf(TransferStatus.class),  // final
        REVERSED,   EnumSet.noneOf(TransferStatus.class)); // final: no double refunds
```

- A FAILED transfer can never become SUCCESSFUL.
- A REVERSED transfer can never be reversed again.
- No going backwards.

## The trick: a guarded update

Checking the rule in Java isn't enough. Two requests can both read "SUCCESSFUL" and both decide to refund. So the database makes the final call ([`TransferStateMachine.java`](../src/main/java/dev/gbolagade/payments/TransferStateMachine.java)):

```sql
UPDATE transfers SET status = 'REVERSED' WHERE id = ? AND status = 'SUCCESSFUL'
```

If 50 requests run this at once, Postgres lets one update the row. The others wait for the row lock, re-check the `WHERE`, find the status is already `REVERSED`, and update **0 rows**. Zero rows means "you lost", and we return `409 illegal_transition`.

## Refunding the money

[`ReversalService.java`](../src/main/java/dev/gbolagade/payments/ReversalService.java) does this in one transaction:

1. **Claim the reversal:** SUCCESSFUL → REVERSED through the state machine. Only one caller wins.
2. **Lock both accounts** in id order (same rule as Day 3).
3. **Check the receiver still has the money.** If they've spent it, throw. The whole transaction rolls back, including the status claim, so the transfer stays SUCCESSFUL.
4. **Move the money back** and write the opposite ledger entries.

## Every change is recorded

Each status change writes a row to `transfer_events` (from, to, reason, time). When a customer asks "where's my money?", support can see every step.

## The files

| File | What it does |
|---|---|
| [`V3__transfer_states.sql`](../src/main/resources/db/migration/V3__transfer_states.sql) | `status` column and the `transfer_events` table |
| [`TransferStatus.java`](../src/main/java/dev/gbolagade/payments/TransferStatus.java) | The rules: which moves are allowed |
| [`TransferStateMachine.java`](../src/main/java/dev/gbolagade/payments/TransferStateMachine.java) | The only code that changes a status (guarded update + event) |
| [`ReversalService.java`](../src/main/java/dev/gbolagade/payments/ReversalService.java) | Refunds once; transfer history |
| [`ReversalController.java`](../src/main/java/dev/gbolagade/payments/ReversalController.java) | `POST /transfers/{id}/reverse`, `GET /transfers/{id}` |
| [`ApiErrors.java`](../src/main/java/dev/gbolagade/payments/ApiErrors.java) | Turns errors into `{"error": ..., "message": ...}` with the right status |
| [`TransferStatusTest.java`](../src/test/java/dev/gbolagade/payments/TransferStatusTest.java) | The rules, no database |
| [`TransferReversalTest.java`](../src/test/java/dev/gbolagade/payments/TransferReversalTest.java) | Reversals against a real Postgres |

## Try it

```bash
# make a transfer, copy its "id"
curl -s -X POST localhost:8080/transfers -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: day4-demo' \
  -d '{"fromAccount":"ada","toAccount":"bayo","amount":150000,"currency":"NGN"}'

curl -i -X POST localhost:8080/transfers/<id>/reverse \
  -H 'Content-Type: application/json' -d '{"reason":"wrong account"}'   # 200

curl -i -X POST localhost:8080/transfers/<id>/reverse                   # 409 illegal_transition

curl -s localhost:8080/transfers/<id>                                    # status + full history
```

## What the tests prove

`mvn test -Dtest='TransferStatusTest,TransferReversalTest'`

- 50 reversal requests at the same instant → exactly 1 refund, 49 get `409`.
- Reversing the same transfer twice → the second is refused; the sender is refunded once.
- The receiver already spent the money → `422`, and the transfer stays SUCCESSFUL.
- FAILED → anything and REVERSED → anything are rejected; no going backwards.
- The history shows every status change.

## Exercises

1. Replace the guarded `UPDATE` with "read the status in Java, then update". Run the 50-at-once test. How many refunds happen?
2. Add a `PARTIALLY_REVERSED` state for refunding part of a transfer. Which moves should be allowed into and out of it?
3. Day 5 preview: a bank sends "FAILED" for a transfer you already marked SUCCESSFUL. What should your webhook handler do?
