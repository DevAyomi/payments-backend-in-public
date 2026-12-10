# Lessons

Each lesson is one piece of a real payments backend, built in Java and Spring Boot. They build on each other: the code in this repo is the finished app so far, and every lesson points you to the exact classes and tests it added.

| Lesson | Topic | Code as it was that day |
|---|---|---|
| [Day 3](day-03-idempotent-transfers.md) | A transfer that never double-charges (idempotency) | `git checkout day-3` |
| [Day 4](day-04-state-machine.md) | A transfer's life: the state machine, and refunds that happen once | `git checkout day-4` |
| [Day 5](day-05-webhooks.md) | Bank webhooks: retries, duplicates and a dead-letter queue | `git checkout day-5` |
| [Day 6](day-06-reconciliation.md) | End-of-day reconciliation: matching the bank's report to the kobo | `git checkout day-6` |
| Day 7 | Load test | coming soon |
| Day 8 | AI support agent ("where's my money?") | coming soon |

(Days 1 and 2 were the intro and my story on LinkedIn: no code.)

## How to follow along

1. Set up the project once (see [Run it](../README.md#run-it)).
2. Check out the lesson's tag, e.g. `git checkout day-3`, to see the code exactly as it was that day.
3. Read the lesson, then run its tests: `mvn test -Dtest=TransferIdempotencyTest`.
4. Try the exercises at the end of each lesson before looking at the next day's code.
5. `git checkout main` brings you back to the latest version.
