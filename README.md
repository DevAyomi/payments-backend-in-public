# Payments backend in public

A payments backend built in public, one piece at a time, in **Java and Spring Boot**. It's modelled on the problems a company like Moniepoint solves every day: transfers that never double-charge, refunds that happen once, webhooks that survive failures, and reconciliation that balances to the kobo.

I'm Gbolagade Winner, a backend and AI engineer in Lagos. I'm sharing each step on [LinkedIn](https://www.linkedin.com/in/gbolagade-winner-5698b4178), and every post links to a lesson here, so you can read the code, run the tests and try the exercises yourself.

## Lessons

| Day | Lesson | Status |
|---|---|---|
| 3 | [A transfer that never double-charges](lessons/day-03-idempotent-transfers.md) | ✅ `git checkout day-3` |
| 4 | [A transfer's life: state machine + refunds that happen once](lessons/day-04-state-machine.md) | ✅ `git checkout day-4` |
| 5 | [Bank webhooks: retries, duplicates and a dead-letter queue](lessons/day-05-webhooks.md) | ✅ `git checkout day-5` |
| 6 | [End-of-day reconciliation: does the bank agree, to the kobo?](lessons/day-06-reconciliation.md) | ✅ `git checkout day-6` |
| 7 | Load test | ⏳ |
| 8 | AI support agent ("where's my money?") | ⏳ |

Days 1 and 2 were the intro and my story on LinkedIn. How to follow along: [lessons/README.md](lessons/README.md).

## What's built so far

- `POST /transfers`: moves money at most once, using an `Idempotency-Key` (Day 3)
- `POST /transfers/{id}/reverse`: refunds a transfer exactly once (Day 4)
- `GET /transfers/{id}`: a transfer and every status change it went through (Day 4)
- `POST /payouts`: send money to another bank; it waits at PROCESSING until the bank answers (Day 5)
- `POST /webhooks/bank`: signed bank webhooks, stored once, retried with backoff, dead-lettered if they keep failing (Day 5)
- `GET /webhooks/dead`, `POST /webhooks/{eventId}/replay`: the dead-letter queue (Day 5)
- `POST /reconciliations?date=…`: upload the bank's end-of-day report (CSV). Every payout is checked to the kobo; stuck ones are finished, the rest are flagged for a person (Day 6)
- `GET /reconciliations/{id}`: a run's totals and every break (Day 6)
- A double-entry ledger, money in kobo as `BIGINT`, and Flyway migrations
- 34 tests against a real PostgreSQL, including 50-requests-at-once race tests

## Run it

Needs **Java 21**, **Maven** and **PostgreSQL**.

```bash
git clone https://github.com/DevAyomi/payments-backend-in-public.git
cd payments-backend-in-public

createdb moniepoint_build        # the app's database
createdb moniepoint_build_test   # the tests' database

mvn test                         # runs all tests
mvn spring-boot:run              # starts the API on :8080
```

The database user defaults to your OS user with no password. Override with `DB_URL`, `DB_USER`, `DB_PASSWORD` (and `TEST_DB_URL` for tests). The bank webhook secret is `BANK_WEBHOOK_SECRET` (default `dev-secret-change-me`). Two demo accounts are created: `ada` with ₦10,000 and `bayo` with ₦0.

```bash
curl -i -X POST localhost:8080/transfers \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 7f1c9a2e-demo' \
  -d '{"fromAccount":"ada","toAccount":"bayo","amount":150000,"currency":"NGN"}'
```

## Project layout

```
src/main/java/dev/gbolagade/payments/   the app
src/main/resources/db/migration/        database migrations (V1, V2, V3, V4…)
src/test/java/dev/gbolagade/payments/   tests, one class per lesson
lessons/                                one guide per day
```
