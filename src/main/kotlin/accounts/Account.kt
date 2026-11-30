package com.ledger.accounts

import kotlinx.serialization.Serializable

@Serializable
data class Account(val accountId: Int, val name: String, val amount: Long)


@Serializable
data class CreateAccountRequest(val name: String, val amount: Long)


@Serializable
data class TransferAmountRequest(val senderId: Int, val receiverId: Int, val amount: Long)

@Serializable
data class TransferAmountResponse(val senderAccount: Account, val receiverAccount: Account)

data class TransferResult(
    val statusCode: Int,
    val body: String,
    val response: TransferAmountResponse? = null
)
