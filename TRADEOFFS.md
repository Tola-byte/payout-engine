# Design decisions and tradeoffs

One rule sits behind most of these: **when we don't know whether money moved, keep it held and find out.** A late payout can be explained to a customer. A double payout may never be recovered.

## 1. Row locks, always lowest account id first

A transfer locks both accounts with `SELECT ... FOR UPDATE` before reading their balances. Without the locks, two transfers could read the same balance and both spend it.

The order matters. If each transfer locked the sender first, Ada paying Bola and Bola paying Ada could each hold the row the other needs. Locking the lowest id first means one of them waits while holding nothing.

**Cost:** transfers that touch the same account run one at a time.

## 2. Hold the money, don't keep the row locked

A provider call can take seconds. Keeping the account locked that long would block everything else the customer does. Instead, a short transaction records a hold, and the lock is released before the call.

**Cost:** two numbers per account instead of one, and every check has to use `balance - held`.

## 3. Idempotency at every step

| Between | What stops a duplicate |
|---|---|
| Client and API | `Idempotency-Key`, backed by a unique constraint. Reusing a key for a different payout returns `409` |
| Kafka and workers | A worker must claim the payout in MySQL, so a repeated message finds nothing to do |
| Us and a provider | The reference `payout-<id>`, the same on every attempt |
| Two results for one payout | The payout row is locked, and only a `PENDING` payout can be settled |

**Cost:** the third one relies on the provider ignoring repeated references. That has to be confirmed with each real provider.

## 4. An outbox between MySQL and Kafka

Writing to MySQL and then to Kafka is a dual write. A crash between the two leaves a payout nobody hears about. So the message is saved in the same transaction as the payout, and a relay copies it to Kafka afterwards.

```mermaid
flowchart LR
    subgraph tx[One transaction]
        Hold[Hold the money]
        Payout[Save the payout]
        Outbox[Save the message]
    end
    tx --> DB[(MySQL)] --> Relay --> Kafka[[Kafka]]
    Relay -->|mark as published<br/>once Kafka confirms| DB
```

If the relay crashes after sending but before marking, the message goes out twice. That is safe because of the claim in section 3.

**Cost:** an extra table, a short delay, and duplicate messages.

**Is Kafka needed here?** Not at this size. Workers could take payouts straight from MySQL, and the requery job already picks up any payout that Kafka doesn't deliver within a minute. Kafka earns its place when other services, such as notifications or fraud checks, need the same events.

## 5. A lane for each bank

Each bank gets 5 workers of its own, known as the bulkhead pattern. With one shared pool, a single slow bank could occupy every worker.

Kafka partitions don't do this job. With the bank code as the key, several banks could still share a partition, and one busy bank would overload its own. Payouts don't depend on each other, so they don't need to stay in order either. The key is the payout id, which spreads messages evenly, and the listener hands each payout to its bank's lane.

**Cost:** payouts waiting in a lane are only in memory. If the app stops they are still `PENDING` in MySQL, so the requery job finds them.

## 6. After a timeout, stay with the same provider

Provider B has never seen a reference that was sent to provider A, so it can't know A already paid. A payout only moves to another provider when we never managed to connect to the first.

**Cost:** if a provider is down for hours, the payouts it might have paid wait for it.

## 7. A circuit breaker for each provider and bank

After 5 failed calls in a row, new payouts for that bank go to the other provider. Every 30 seconds one payout is let through to test the first provider again. The breaker is kept per bank because a provider can lose its link to one bank while the rest still work.

A declined payout doesn't count as a failure. "Wrong account number" is a clear answer from a healthy provider.

**Cost:** each app instance learns about an outage on its own, because the state is in memory.

## 8. Attempt numbers as fencing tokens

A worker can freeze, for example in a long garbage collection pause, and wake up after another worker has taken over.

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant DB as MySQL
    participant W2 as Worker 2
    participant A as Provider A

    W1->>DB: claim, attempt 1
    Note over W1: freezes
    W2->>DB: claim, attempt 2
    W2->>DB: assign A if attempt is still 2
    DB-->>W2: 1 row updated
    W2->>A: pay
    Note over W1: wakes up, chooses provider B
    W1->>DB: assign B if attempt is still 1
    DB-->>W1: 0 rows updated
    Note over W1: stops without sending
```

A lock with a time limit wouldn't solve this, because it can expire while its owner is frozen.

**Cost:** one extra update before the first send.

## 9. Reconciliation fixes only what is certain

| We say | The provider says | Action |
|---|---|---|
| Pending | Paid | Mark it paid |
| Failed | Paid | Flag it: the customer has the money back and may have spent it |
| Paid | Nothing | Flag it: we took the money but nobody may have been paid |
| Sent through A | B paid it | Flag it: it may have been paid twice |
| Different amount or unknown reference | | Flag it |

**Cost:** someone has to work through the flags. An automatic fix would be faster, but it could make a money problem worse.

## 10. Batches pay what they can

If the balance covers 900 of 1,000 salaries, 900 are paid and 100 fail with `INSUFFICIENT_FUNDS`. The batch is saved in one transaction, so a crash can't leave half of it behind.

**Cost:** list order decides who misses out. Some companies would rather reject the whole batch, so a real product should let them choose.

## Load test: what runs out first

Everything ran on one busy laptop (Apple M1): the app, MySQL, Kafka, the simulated providers and the load generator. Treat the numbers as a comparison between setups, not as what a real server would do. Each simulated bank call takes 100 ms, and the payouts are spread over 5 banks and 999 customer accounts.

| Setup | Payouts finished per second |
|---|---|
| 5 workers per bank | 98 |
| 20 workers per bank | 79 to 103 |
| 20 workers per bank, 30 database connections instead of 10 | 91 |
| 20 workers per bank, **settlement account split into 10 rows** | **163 to 174** |
| Split into 10 rows, and 30 database connections | 207 |

- **The settlement row runs out first.** Four times the workers made no real difference, because almost every payout waited for that one row.
- **Splitting it about doubled the speed.** It wasn't ten times faster, because something else then becomes the limit.
- **Extra connections helped only after the split**, and only a little (one run each).

The split was an experiment and isn't in the code.

Accepting payouts is faster than finishing them. With 32 clients, the API accepted 528 requests per second (p99 144 ms) across 999 accounts, and 257 per second (p99 293 ms) when every request used the same account, because they queue for that account's row.

After every worker run, the ledger still added up to zero, nothing was left on hold, and no payout was settled twice.

## What I'd change at a larger scale

- **Settlement account:** split it into several rows, as tested above, or record only the entries and add up the balance later.
- **Reconciliation:** each run reads the whole 48-hour report into memory. I'd process it as a stream.
- **Outbox:** published messages are never deleted. I'd add a cleanup job.
- **Circuit breakers:** I'd share their state between app instances if learning separately proved too slow.
