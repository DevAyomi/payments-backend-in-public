# Day 6: Reconciliation, or "does the bank agree with us, to the kobo?"

`git checkout day-6` to see the code as it was for this lesson.

## The problem

"Your money will be reversed within 24 hours." Why 24 hours, and not 24 seconds?

On Day 5, the bank told us how each payout ended by sending a webhook. Most of the time that works. But sometimes the webhook never comes: the bank timed out, our server was restarting, a network link dropped. The payout sits at PROCESSING, and nobody knows whether the money landed.

- **Refund too early** and, if the money did land, it has gone out twice.
- **Wait forever** and the customer is stuck at "pending".

Even when every webhook arrives, are our records right? A wrong amount, a payout the bank never received, a payment we never made: you only find these by checking.

So at the end of each day, the bank sends a **settlement report**: every payout it received that day, and what happened to it. **Reconciliation** is checking that report against our own records, line by line, to the kobo.

## The idea

```
the bank's report (CSV) ──► POST /reconciliations?date=2026-12-10
                                      │
                 1. save it once (the file's SHA-256 is unique)
                 2. lock that day's payouts, in id order
                 3. FULL OUTER JOIN: our payouts ⟷ the bank's lines
                                      │
        ┌─────────────────────────────┼──────────────────────────────┐
   both agree                 ours is PROCESSING              anything else
   → matched                  → take the bank's answer        → NEEDS_REVIEW
                                (AUTO_FIXED, refund once)       (a person decides)
```

## The breaks

A **break** is any line where the two sides don't agree.

| Break | What it means | What happens |
|---|---|---|
| `STUCK_PROCESSING` | The bank's webhook never reached us, but the report has the answer. | **AUTO_FIXED.** SUCCESSFUL completes the payout. FAILED refunds the sender, once. |
| `STATUS_MISMATCH` | We say SUCCESSFUL, the bank says FAILED: the money never left, and the customer is owed it. Or the other way round: we refunded, but the bank paid out, so we're short. | NEEDS_REVIEW |
| `AMOUNT_MISMATCH` | Even ₦0.01 out. | NEEDS_REVIEW |
| `MISSING_AT_BANK` | We sent it, but the report doesn't list it. | NEEDS_REVIEW |
| `UNKNOWN_TO_US` | The bank lists a payout we never made. | NEEDS_REVIEW |
| `DUPLICATE_LINE` | The same payout is listed twice. | NEEDS_REVIEW |

The rule is **never move money on a guess**. We fix a payout on our own only when we were waiting for exactly this answer and the amounts agree. When the two sides contradict each other, the bank has told us two different things, and a person has to look.

## The tricks

**1. One query lines both sides up.** ([`ReconciliationService.java`](../src/main/java/dev/gbolagade/payments/ReconciliationService.java))

```sql
WITH bank AS (... the report's lines ...), ours AS (... that day's payouts ...)
SELECT coalesce(o.id, b.reference) AS transfer_id, o.amount, o.status, b.amount, b.status
FROM ours o
FULL OUTER JOIN bank b ON b.reference = o.id
```

An inner join would quietly drop the rows that have no partner, and those are exactly the dangerous ones: money we sent that the bank never got, and money the bank paid that we never sent. `FULL OUTER JOIN` keeps both sides, with `NULL` where one is missing.

**2. The same report twice changes nothing.** `file_sha256` is unique, so:

```sql
INSERT INTO settlement_reports (...) VALUES (...) ON CONFLICT (file_sha256) DO NOTHING RETURNING id
```

No id back means we've seen this file, so we return the first run's result. Twenty uploads at the same instant give one run. It's the Day 3 idempotency trick again.

**3. Lock, then compare.** The payouts being checked are locked first (`ORDER BY id FOR UPDATE`), so a late webhook can't change one between the comparison and the fix.

**4. One path for refunds.** A stuck payout is finished by [`PayoutSettlement.java`](../src/main/java/dev/gbolagade/payments/PayoutSettlement.java), the same code the Day 5 webhooks now use. Both go through the guarded `PROCESSING → FAILED` move, so if a late webhook and the report arrive together, one wins and the other changes nothing. The customer is refunded once.

**5. Money is never a double.** Banks send naira: `1500.00`. [`SettlementFile.java`](../src/main/java/dev/gbolagade/payments/SettlementFile.java) turns it into kobo with `BigDecimal`, and `longValueExact()` refuses half a kobo. In floating point, `0.1 + 0.2` is `0.30000000000000004`.

**6. One bad line rejects the whole file.** Reconciling half a report is worse than not reconciling: you'd think the day was checked when it wasn't.

**7. A business day is a Lagos day.** It starts at midnight in Lagos, which is 23:00 UTC the day before. A payout made at 00:30 Lagos time belongs to today, even though it's still yesterday in UTC.

**8. Locks in the same order, always.** Refunds lock the sender and `bank_settlement`. When one run refunds several senders, it takes all those locks up front, sorted by id, so it can never deadlock with a payout that locks the same accounts.

## The files

| File | What it does |
|---|---|
| [`V5__settlement_reconciliation.sql`](../src/main/resources/db/migration/V5__settlement_reconciliation.sql) | `settlement_reports`, `settlement_lines`, `reconciliation_breaks` |
| [`SettlementFile.java`](../src/main/java/dev/gbolagade/payments/SettlementFile.java) | Reads the bank's CSV; naira to kobo with `BigDecimal` |
| [`ReconciliationService.java`](../src/main/java/dev/gbolagade/payments/ReconciliationService.java) | Save once, lock, `FULL OUTER JOIN`, fix or flag, totals |
| [`PayoutSettlement.java`](../src/main/java/dev/gbolagade/payments/PayoutSettlement.java) | Finishes a PROCESSING payout; shared with the Day 5 webhooks |
| [`ReconciliationController.java`](../src/main/java/dev/gbolagade/payments/ReconciliationController.java) | `POST /reconciliations?date=…` and `GET /reconciliations/{id}` |
| [`ReconciliationTest.java`](../src/test/java/dev/gbolagade/payments/ReconciliationTest.java) | Every case above, against a real Postgres |

## Try it

```bash
# 1. Send NGN 1,500 to another bank. Its webhook never comes. Copy the "id".
curl -s -X POST localhost:8080/payouts -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: day6-demo' \
  -d '{"fromAccount":"ada","bankAccount":"0123456789","amount":150000}'

# 2. That night, the bank's report says it failed.
printf 'reference,amount,status\n<id>,1500.00,FAILED\n' > report.csv
curl -s -X POST "localhost:8080/reconciliations?date=$(TZ=Africa/Lagos date +%F)" \
  -H 'Content-Type: text/csv' --data-binary @report.csv     # 201, "autoFixed": 1

# 3. Send the same report again: 200, the same result, no second refund.
curl -s -X POST "localhost:8080/reconciliations?date=$(TZ=Africa/Lagos date +%F)" \
  -H 'Content-Type: text/csv' --data-binary @report.csv

# 4. Ada has her NGN 1,500 back, and the history says why.
curl -s localhost:8080/transfers/<id>
```

## What the tests prove

`mvn test -Dtest=ReconciliationTest`

- A report that agrees with us → every line matched, difference 0.
- A payout stuck at PROCESSING → finished from the report. If the bank says FAILED, the sender is refunded **once**, even when the report is sent again.
- Every other break (status, amount, missing, unknown, duplicate) → flagged for a person, and **no money moves**. The difference in the totals is exactly what the breaks explain.
- The same report 20 times at the same instant → 1 run, 19 replays, one refund.
- Late webhooks and the report arriving together → each payout refunded exactly once.
- Half a kobo on one line → the whole file is rejected, and nothing is saved.
- 10,000 payouts, with 6 problems hidden in the report → all 6 found: 2 fixed, 4 flagged for a person. It takes about half a second on my laptop.

34 tests in total, all passing.

## Exercises

1. A payout sent at 23:59 shows up in tomorrow's report, so today it's `MISSING_AT_BANK`. Make that break clear itself when tomorrow's report matches it.
2. Add an endpoint for a person to close a break, recording who and why. Make it impossible to close one twice.
3. Our own books should balance too: `bank_settlement`'s balance should equal its ledger credits minus its debits. Write that check.
4. The bank's report is now 2 million lines. What would you change? (Hint: stream the file instead of reading it into memory, and load it with Postgres `COPY`.)

Day 7 preview: a load test. How many transfers a second before something breaks?
