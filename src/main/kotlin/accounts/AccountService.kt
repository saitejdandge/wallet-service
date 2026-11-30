package com.ledger.accounts

import java.util.UUID

class AccountService(private val accountRepository: AccountRepository) {

    suspend fun createAccount(account: CreateAccountRequest): Account {
        require(account.name.isNotBlank()) { "Name must not be blank" }
        require(account.amount >= 0) { "Amount must not be negative" }

        return accountRepository.createAccount(account.copy(name = account.name.trim()))
    }

    suspend fun transferAmount(
        transferAmountRequest: TransferAmountRequest,
        idempotencyKey: String?
    ): TransferResult {
        val keyText = idempotencyKey?.trim()
        require(!keyText.isNullOrEmpty()) { "Idempotency-Key header is required" }
        val key = runCatching { UUID.fromString(keyText) }
            .getOrElse { throw IllegalArgumentException("Idempotency-Key must be a UUID") }
        require(transferAmountRequest.amount > 0) { "Amount must be more than zero" }
        require(transferAmountRequest.senderId != transferAmountRequest.receiverId) {
            "Sender and receiver must be different accounts"
        }

        return accountRepository.transferAmount(transferAmountRequest, key)
    }

}
