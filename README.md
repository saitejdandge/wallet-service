# Wallet Service

A small wallet service used to explore the engineering problems behind safe money movement.

The implementation starts with a mutable balance per account and progressively adds the pieces needed for a reliable transfer:

* PostgreSQL transactions
* row-level locking with `SELECT ... FOR UPDATE`
* deterministic lock ordering to avoid deadlocks
* idempotency keys for safe client retries
* a HikariCP connection pool
* concurrent-transfer performance tests

The companion design story is in the [Wallet Service blog series](https://blog.saitej.me/projects/wallet-service/). The longer-term ledger, partitioning, Kafka and reconciliation design is discussed there; the current service is the working wallet prototype rather than the completed ledger implementation.

## Repository

* [GitHub repository](https://github.com/saitejdandge/wallet-service)
* [Wallet Service blog series](https://blog.saitej.me/projects/wallet-service/)

## Stack

* Kotlin
* Ktor
* PostgreSQL
* JDBC
* HikariCP
* kotlinx.serialization
* k6 for load testing

## API

### Create an account

```http
POST /accounts
Content-Type: application/json

{
  "name": "Asha",
  "amount": 500
}
```

### Transfer money

`Idempotency-Key` is required. Reuse the same UUID when retrying the same request.

```http
POST /accounts/transfer
Content-Type: application/json
Idempotency-Key: 9f1c2a4e-5b7d-4e3a-8c21-0d6f4b2e7a11

{
  "senderId": 1,
  "receiverId": 2,
  "amount": 100
}
```

The service returns the original stored response when it receives the same idempotency key again. Reusing a key with a different request returns `409 Conflict`.

### Health check

```http
GET /health
```

## Run locally

### 1. Start PostgreSQL

Docker is the easiest way to start a local database:

```bash
docker run -d \
  --name wallet-postgres \
  -e POSTGRES_USER=wallet \
  -e POSTGRES_PASSWORD=wallet \
  -e POSTGRES_DB=wallet \
  -p 5432:5432 \
  postgres:16-alpine
```

### 2. Start the service

From the repository root:

```bash
./gradlew run
```

The default configuration connects to:

```text
jdbc:postgresql://localhost:5432/wallet
```

The server listens on `http://localhost:8080`.

## Test and build

```bash
./gradlew test
./gradlew build
```

## Performance tests

The performance harness starts PostgreSQL and the service, runs a k6 scenario, checks the final balances, and records lock waits and deadlocks.

```bash
./performance/run.sh concurrent-transfers-same-accounts 100 60s
```

This scenario sends many concurrent transfers between the same two accounts. It is intentionally the worst case for row locking: every request wants the same account rows.

Set `POOL_SIZE` to compare different connection-pool sizes:

```bash
POOL_SIZE=20 ./performance/run.sh concurrent-transfers-same-accounts 100 60s
```

See [`performance/README.md`](performance/README.md) and the scenario observations for the measurements and what they mean.

## Current design

Each transfer:

1. borrows a connection from HikariCP,
2. starts a database transaction,
3. inserts or checks the idempotency key,
4. locks both account rows in ascending id order,
5. checks the sender balance,
6. updates the sender and receiver,
7. stores the response against the idempotency key,
8. commits the money and response together.

The lock is taken in a consistent order so transfers in opposite directions do not deadlock. The idempotency record is committed with the money so a timeout and retry cannot move the same payment twice.

The current prototype stores balances in `accounts.amount`. The append-only double-entry ledger described in the blog is the next design step, not a claim about the current schema.

## How the design evolves

The blog follows the service as the requirements become harder:

1. **Start with a simple wallet.** Store one balance per account and move money with two updates.
2. **Make the transfer atomic.** Put both updates inside `BEGIN ... COMMIT`, so a crash cannot save only one side.
3. **Handle concurrent transfers.** Lock the account rows with `SELECT ... FOR UPDATE`, always in ascending account-id order.
4. **Make retries safe.** Store an idempotency key and the response in the same transaction as the money movement.
5. **Add an audit trail.** Replace mutable balance history with double-entry debit and credit records.
6. **Deal with hot accounts.** Split the platform account when every top-up starts waiting on the same row.
7. **Keep the ledger manageable.** Estimate its growth and partition it by month.
8. **Tell other systems what happened.** Use a transactional outbox and Kafka for notifications, reports and reconciliation.

The current repository implements the first four steps. The later ledger and event-driven steps are design work documented in the series.

## License

This project is for learning and experimentation. It is not a production payment system.
