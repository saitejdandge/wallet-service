# Performance tests

Checks that transfers stay correct and fast when many users act at the same time.

## Run

```bash
./performance/run.sh concurrent-transfers-same-accounts 100 60s
#                    scenario                           users duration
```

Needs Docker, `curl`, `jq` and free ports 8081 and 5665. The script starts PostgreSQL and the wallet-service, runs k6, checks the money and stops what it started. It saves the numbers to `results/`.

While the test is running, open the live k6 dashboard at [http://localhost:5665](http://localhost:5665). It disappears when the test ends.

Run it without arguments to list the scenarios. `POOL_SIZE=20 ./performance/run.sh ...` changes the number of database connections.

## Scenarios

Each scenario is a folder with the k6 script and the observations to make.

| Scenario | What it does |
|---|---|
| [`concurrent-transfers-same-accounts`](scenarios/concurrent-transfers-same-accounts/observations.md) | Many users send money from one sender to one receiver. Measures lock waiting. |

A new scenario is a new folder in `scenarios/` with a `scenario.js` and an `observations.md`.

## Layout

```text
performance/
├── run.sh
├── scenarios/
│   └── concurrent-transfers-same-accounts/
│       ├── scenario.js        the k6 script
│       └── observations.md    what to observe and what to expect
└── results/                   one file per run
```
