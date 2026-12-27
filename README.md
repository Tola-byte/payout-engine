# payout-engine

Sends money to bank accounts through providers that can be slow, down, or unclear about what happened, without losing a payout or paying one twice.

The hard case is a timeout. When a provider doesn't answer, it may or may not have paid. Refund the customer and the payment may still go through; send it again carelessly and it may go through twice. Most of the design comes from that problem.

Built with Java 25, Spring Boot, MySQL and Kafka. The providers are simulated, so everything runs on one machine.

## Architecture

```mermaid
flowchart TD
    Client -->|POST /payouts or /batches| API
    API -->|hold + payout + message,<br/>in one transaction| DB[(MySQL)]
    DB -->|new payouts| Relay[Outbox relay]
    Relay --> Kafka[[Kafka]]
    Kafka --> Lanes[Bank lanes]
    DB -->|payouts without a clear answer| Requery[Requery job]
    Requery --> Lanes
    Lanes --> Router[Router and circuit breakers]
    Router --> A[Provider A]
    Router --> B[Provider B]
```

Results go back to MySQL, and reconciliation later checks them against each provider's own report.

- **Ledger**: moves money between accounts. Every transfer writes two entries that add up to zero.
- **Payout API**: holds the money and answers `202 Accepted` straight away. It never calls a provider.
- **Outbox relay**: copies new payouts from MySQL to Kafka.
- **Bank lanes**: a small pool of workers for each bank, so a slow bank only delays its own payouts.
- **Router**: picks a provider for each new payout, and avoids ones that keep failing.
- **Requery job**: chases payouts that don't have a clear answer yet.
- **Reconciliation**: compares our records with what each provider says it paid.

## How a payout works

Each account has a total balance and a held amount. What it can spend is the difference.

| | Total | Held | Available |
|---|---|---|---|
| Before | ₦10,000 | ₦0 | ₦10,000 |
| ₦4,000 payout requested | ₦10,000 | ₦4,000 | ₦6,000 |
| The provider paid | ₦6,000 | ₦0 | ₦6,000 |
| *or* the provider declined | ₦10,000 | ₦0 | ₦10,000 |

1. **Request**: lock the account, check the idempotency key, check the available balance, then save the hold, the payout and an outbox message in one transaction.
2. **Claim**: a worker takes the payout and schedules the next attempt *before* calling the provider, so a crash can't lose it.
3. **Send**: call the provider with no database lock held.
4. **Settle**: on a clear answer, take the money or release the hold. Otherwise keep holding it and ask again after 10s, 30s, 1m, 5m, then every 30m.
5. **Escalate**: after 24 hours without a clear answer, stop trying and flag it for a person.

### When the provider doesn't answer

```mermaid
sequenceDiagram
    participant W as Worker
    participant DB as MySQL
    participant P as Provider A

    W->>DB: claim payout-7, attempt 1
    W->>DB: assign provider A
    W->>P: pay payout-7
    Note over P: the request is stuck in the network
    W--xP: timeout after 5s
    Note over DB: still PENDING, money still held
    W->>DB: claim payout-7, attempt 2
    W->>P: what happened to payout-7?
    P-->>W: never heard of it
    W->>P: pay payout-7 (same reference)
    P-->>W: paid
    W->>DB: take the money, mark SUCCEEDED
    Note over P: the stuck request arrives,<br/>same reference, not paid again
```

### What each answer means

```mermaid
flowchart TD
    Send[Send to a provider] --> Answer{What came back?}
    Answer -->|Paid| Take[Take the money<br/>SUCCEEDED]
    Answer -->|Declined| Release[Release the hold<br/>FAILED]
    Answer -->|Timeout, error or<br/>no clear answer| Hold[It may have paid<br/>Keep the hold and wait]
    Hold --> Ask[Ask the same provider<br/>No record? Send again,<br/>same reference]
    Ask --> Answer
```

There is one exception. If we couldn't even connect on the first send, the request never left us, so it's safe to try the next provider.

## Run it

You need Docker, and a JDK to start Gradle (17 or newer). Gradle downloads Java 25 if it's missing.

```bash
docker compose up -d --wait
./gradlew bootRun
```

There is no endpoint for creating accounts, so add one in another terminal. Amounts are in kobo (₦1 = 100 kobo).

```bash
docker compose exec mysql mysql -upayout -ppayout payout_engine \
  -e "INSERT INTO accounts (id, name, balance_kobo) VALUES (1, 'Ada', 1000000)"
```

Send ₦4,000 to an account whose provider pays but answers too late:

```bash
curl -i localhost:8080/payouts \
  -H 'Idempotency-Key: first-payout' \
  -H 'Content-Type: application/json' \
  -d '{"accountId": 1, "amountKobo": 400000, "bankCode": "058", "bankAccountNumber": "0000000002"}'
```

Use the `id` from the response to follow it. It stays `PENDING` through the timeout, then becomes `SUCCEEDED` after about 10 seconds:

```bash
curl localhost:8080/payouts/1
```

The last digit of the account number chooses what the simulated provider does:

| Last digit | Behaviour |
|---|---|
| 1 | Declines |
| 2 | Pays, but answers too late |
| 3 | The first request gets stuck and arrives after the timeout |
| 5 | Unpredictable: a random mix, plus server errors |
| Any other | Pays straight away |

## API

| Endpoint | What it does |
|---|---|
| `POST /payouts` | Request a payout. Needs an `Idempotency-Key` header |
| `GET /payouts/{id}` | One payout and its status |
| `POST /batches` | Up to 1,000 payouts from one account. Pays what the balance covers, in order. Needs an `Idempotency-Key` header |
| `GET /batches/{id}` | How many are pending, paid and failed |
| `GET /batches/{id}/payouts` | Every payout in the batch, with the reason for any failure |
| `GET /reconciliation/issues` | Differences a person needs to look into |

## Tests

```bash
./gradlew test
```

The tests start their own MySQL and Kafka containers. Most cover one behaviour each, such as competing debits, opposite transfers that could deadlock, duplicate requests, or a slow bank.

[ChaosTests](src/test/java/dev/payout/engine/ChaosTests.java) breaks everything at once. Providers stall and return errors, workers freeze and crash, and every request is sent twice. At the end, each successful payout must have been paid exactly once, no failed payout may have been paid, and the ledger must add up to zero.

## Load test

On one laptop it finishes about 100 payouts per second, and the API accepts about 500 requests per second. The limit is a single database row that every successful payout updates. Splitting that row into ten about doubled the speed. [TRADEOFFS.md](TRADEOFFS.md#load-test-what-runs-out-first) has the full results.

The script needs Java 25, and ports 3307, 8080, 8090, 8091 and 9092 free:

```bash
./gradlew bootJar
load-test/run.sh workers 5:100ms 20:100ms   # <workers per bank>:<bank latency>
load-test/run.sh api
```

## Design decisions

[TRADEOFFS.md](TRADEOFFS.md) explains each decision, what it costs, and what I'd change at a larger scale.

## Not included

This is a refresher project and isn't ready for real money. It has no authentication, no real provider integrations, no fees or limits, and no screen for resolving flagged payouts.
