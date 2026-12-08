# Day 3: A transfer that never double-charges

`git checkout day-3` to see the code as it was for this lesson.

## The problem

You send ₦5,000. The app spins. The network drops before the response comes back, so the app tries again.

Did you just send ₦10,000?

In payments, a retry is not a bug. It's normal: phones lose signal, servers time out, users tap "Send" twice. The server has to expect it.

## The idea: idempotency

Every request carries an **Idempotency-Key**, a unique ID the app generates once per payment. The rule:

> Same key → same answer, every time. Money moves at most once.

## How it works

All of this happens in **one database transaction** ([`TransferService.java`](../src/main/java/dev/gbolagade/payments/TransferService.java)):

1. **Claim the key** with `INSERT ... ON CONFLICT DO NOTHING`. If another request with the same key is mid-flight, Postgres makes this one wait until the first commits, then it replays the saved response instead of running the transfer again.
2. **Lock both accounts** with `SELECT ... FOR UPDATE`, always in id order, so two people sending money to each other at the same moment can't deadlock.
3. **Check the balance, move the money, write a debit and a credit** (a double-entry ledger).
4. **Save the response** against the key, so every retry gets exactly the same answer.

If the server crashes halfway, everything rolls back and the key isn't saved, so the retry runs cleanly. No half-sent money.

Other rules:
- Same key with a different body → `422 idempotency_key_reused` (refuse rather than guess).
- Failures like insufficient funds are remembered too, so a retry gets the same answer.
- Money is stored in **kobo as `BIGINT`**. Never floats.
- Replays carry the header `Idempotent-Replayed: true`.

## The files

| File | What it does |
|---|---|
| [`V1__accounts_transfers_idempotency.sql`](../src/main/resources/db/migration/V1__accounts_transfers_idempotency.sql) | Tables: accounts, transfers, ledger_entries, idempotency_keys |
| [`TransferController.java`](../src/main/java/dev/gbolagade/payments/TransferController.java) | `POST /transfers`, requires the `Idempotency-Key` header |
| [`TransferService.java`](../src/main/java/dev/gbolagade/payments/TransferService.java) | Steps 1–4 above |
| [`TransferIdempotencyTest.java`](../src/test/java/dev/gbolagade/payments/TransferIdempotencyTest.java) | The tests below |

## Try it

```bash
curl -i -X POST localhost:8080/transfers \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 7f1c9a2e-demo' \
  -d '{"fromAccount":"ada","toAccount":"bayo","amount":150000,"currency":"NGN"}'
```

Run it twice with the same key. The second response is identical and has `Idempotent-Replayed: true`. Ada is charged once.

## What the tests prove

`mvn test -Dtest=TransferIdempotencyTest`

- 50 identical requests fired at the same instant → 1 transfer, 1 debit, 1 credit, every caller gets the same transfer id.
- 50 different ₦1,000 transfers racing against a ₦10,000 balance → exactly 10 succeed, the balance never goes below zero.
- Same key, different amount → rejected.
- Insufficient funds is remembered, so the retry gets the same 422.
- No key → 400.

The tests release all 50 threads at once with a `CountDownLatch`, then check the database: balances, number of transfers, number of ledger rows. If anything raced, the counts would be off.

## Exercises

1. Remove `ORDER BY id` from the account lock. Write a test that fires A→B and B→A transfers at the same time. What happens?
2. Change the amount column to `DOUBLE PRECISION` and add up `0.1 + 0.2` ten thousand times. Why do payment systems store kobo?
3. Idempotency keys are kept forever right now. How would you expire them after 24 hours safely?
