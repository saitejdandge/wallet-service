## Wallet service

we need a simple wallet service, where we can have couple of accounts.

Each account can have
* accountId
* name
* balance


Accounts can transfer the money to each other.

### Requirements

* We can create an account with some opening balance
* We can transfer amount from account A to account B only if
  * account A has sufficient balance to transfer
  * account B exists in the system
  * We shouldn't double transfer the amount.
  * Total integrity of the system should hold true even with high contention.
* Expect high contention, Ensure the system integrity is preserved
* Document the performance under high contention
* If possible do chaos testing and test the resilence of the system.


## Solution

* We assume we are dealing with single database at this point.
* We need to document the upper limit of traffic

### Database entities

We create account table which has

### accounts table

| Column    | Type          | Constraint |
|-----------|---------------|------------|
| accountId | BIGINT        | Primary key |
| name      | VARCHAR(20)   | Not null    |
| balance   | NUMERIC(19,4) | Not null    |