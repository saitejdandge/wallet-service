# Concurrent transfers between the same two accounts

## Use case

Many users send money from the same sender account to the same receiver account at the same moment.

```text
 N users (k6)
        │  POST /accounts/transfer   sender ──▶ receiver, amount 1
        ▼
 wallet-service ──▶ connection pool (10) ──▶ PostgreSQL
                                                │
                                   every transfer locks the rows of both accounts,
                                   so the transfers queue up on those two rows
```

This is the worst case for row locks: only one transfer can work at a time, all others wait.

## What we want to know

| Question | Where to look |
|---|---|
| How many transfers per second can one pair of accounts take? | Result file: requests per second |
| How slow does one transfer get when many wait? | Result file: latency p50, p95, p99 |
| At how many users does the service start to fail? | Result file: failed requests |
| Is any money lost or created? | Result file: total at the start vs total at the end |
| Are transfers saved although the client saw a failure? | Result file: saved but not confirmed to the client |
| Do sessions wait for locks? Any deadlocks? | Result file: sessions waiting for a lock, deadlocks |
| Does a bigger connection pool help? | Compare runs with different `POOL_SIZE` |

## Configurations

| Setting | How to change | Default |
|---|---|---|
| Users at the same time | 2nd argument of `run.sh` | 100 |
| Duration | 3rd argument of `run.sh` | 60s |
| Connection pool size | `POOL_SIZE=20 ./performance/run.sh ...` | 10 |
| Money in sender at start | `INITIAL_AMOUNT` in `run.sh` | 1000000 |
| Money in each transfer | `TRANSFER_AMOUNT` in `run.sh` | 1 |

Change one thing at a time, so you know what caused the difference.

## Runs

### 1. More users, same pool (pool size 10)

```bash
./performance/run.sh concurrent-transfers-same-accounts <users> 60s
```

| Users | Duration | Requests/s | p50 | p95 | p99 | Failed requests | Lock waits (max) | Deadlocks | Money |
|---|---|---|---|---|---|---|---|---|---|
| 1 | 60s | | | | | | | | |
| 10 | 10s | 796 | 4 ms | 59 ms | 130 ms | 0 | 16 | 0 | PASS |
| 100 | 60s | 901 | 106 ms | 236 ms | 379 ms | 0 | 9 | 0 | PASS |
| 1000 | 60s | | | | | | | | |
| 20000 | 60s | 570 | 7.9 s | 38.2 s | 55.8 s | 20280 of 52342 | 9 | 0 | PASS |

### 2. Same users, different pool (100 users)

```bash
POOL_SIZE=<size> ./performance/run.sh concurrent-transfers-same-accounts 100 60s
```

| Pool size | Requests/s | p50 | p95 | p99 | Failed requests | Lock waits (max) | Deadlocks | Money |
|---|---|---|---|---|---|---|---|---|
| 5 | | | | | | | | |
| 10 | 901 | 106 ms | 236 ms | 379 ms | 0 | 9 | 0 | PASS |
| 20 | | | | | | | | |
| 50 | | | | | | | | |

## While it runs

Open the live dashboard at [http://localhost:5665](http://localhost:5665) and watch:

| Graph | Good | Bad |
|---|---|---|
| Request rate | A flat line | Drops or goes to zero |
| Request duration | A flat line | Keeps climbing: the queue grows faster than it empties |
| Failed requests | Zero | Rising: requests time out |

## After the run

`run.sh` checks these and writes them to `results/`:

| Check | Must be |
|---|---|
| Total at the end | Equal to total at the start. Otherwise money was created or lost, a bug whatever the speed |
| Deadlocks | 0 |
| Saved but not confirmed to the client | 0. Otherwise a client that retries sends the money twice |

## What we learned so far

* Requests per second stays around 800 to 900, whatever the number of users. Only one transfer holds the two row locks at a time, so more users only make the queue longer.
* Latency grows with the queue: p50 is 4 ms with 10 users and 106 ms with 100 users.
* At 20000 users the service is overloaded: 39% of requests time out on the client after 60 seconds and throughput drops to 570 requests per second.
* Money is always correct and there are no deadlocks, even when overloaded.
* When a request times out, the transfer can still be saved later: 5888 transfers in the 20000 user run. The client thinks it failed, but the money moved.
