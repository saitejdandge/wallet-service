package com.ledger.accounts

class AccountNotFoundException(message: String) : RuntimeException(message)

class InsufficientFundsException(message: String) : RuntimeException(message)

class IdempotencyKeyReuseException(message: String) : RuntimeException(message)
