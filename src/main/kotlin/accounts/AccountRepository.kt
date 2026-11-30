package com.ledger.accounts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Statement
import java.util.UUID
import javax.sql.DataSource


class AccountRepository(private val dataSource: DataSource) {

    companion object {
        private const val CREATE_TABLE_ACCOUNTS =
            "CREATE TABLE IF NOT EXISTS ACCOUNTS (ID SERIAL PRIMARY KEY, NAME VARCHAR(255), AMOUNT BIGINT);"
        private const val INSERT_ACCOUNTS = "INSERT INTO accounts (name, amount) VALUES (?, ?)"
        private const val SELECT_ACCOUNTS_FOR_UPDATE =
            "SELECT id, name, amount FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE"
        private const val UPDATE_AMOUNT = "UPDATE accounts SET amount = ? WHERE id = ?"

        private const val CREATE_IDEMPOTENCY_KEYS = """
            CREATE TABLE IF NOT EXISTS IDEMPOTENCY_KEYS (
                IDEM_KEY UUID PRIMARY KEY,
                REQUEST_HASH VARCHAR(64) NOT NULL,
                RESPONSE_STATUS INT NOT NULL DEFAULT 0,
                RESPONSE_BODY TEXT NOT NULL DEFAULT '',
                CREATED_AT TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
        """
        private const val INSERT_KEY = """
            INSERT INTO IDEMPOTENCY_KEYS (IDEM_KEY, REQUEST_HASH, RESPONSE_STATUS, RESPONSE_BODY)
            VALUES (?, ?, 0, '')
            ON CONFLICT (IDEM_KEY) DO NOTHING
        """
        private const val SELECT_KEY =
            "SELECT REQUEST_HASH, RESPONSE_STATUS, RESPONSE_BODY FROM IDEMPOTENCY_KEYS WHERE IDEM_KEY = ?"
        private const val SAVE_RESULT =
            "UPDATE IDEMPOTENCY_KEYS SET RESPONSE_STATUS = ?, RESPONSE_BODY = ? WHERE IDEM_KEY = ?"

    }

    init {
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.executeUpdate(CREATE_TABLE_ACCOUNTS) }
            connection.createStatement().use { it.executeUpdate(CREATE_IDEMPOTENCY_KEYS) }
        }
    }

    suspend fun createAccount(account: CreateAccountRequest): Account = withContext(Dispatchers.IO) {
        // borrow a connection from the pool, it goes back to the pool at the end of use { }
        dataSource.connection.use { connection ->
            connection.prepareStatement(INSERT_ACCOUNTS, Statement.RETURN_GENERATED_KEYS).use { statement ->
                statement.setString(1, account.name)
                statement.setLong(2, account.amount)
                statement.executeUpdate()

                statement.generatedKeys.use { generatedKeys ->
                    if (generatedKeys.next()) {
                        Account(accountId = generatedKeys.getInt(1), account.name, account.amount)
                    } else {
                        throw Exception("Unable to retrieve the id of the newly inserted account")
                    }
                }
            }
        }
    }

    /**
     * BEGIN:
     *  Try to insert idempotent key
     *      if key is present: return the response hash saved at key level
     *      else: continue to next step
     *  lock the both account rows
     *  <applicationLogic>
     *         find the accounts in the system
     *         ensure balance is enough to perform the operation
     *  <applicationLogic>
     *  update sender row
     *  update receiver row
     * COMMIT;
     */
    suspend fun transferAmount(
        transferAmountRequest: TransferAmountRequest,
        idempotencyKey: UUID
    ): TransferResult =
        withContext(Dispatchers.IO) {
            val senderId = transferAmountRequest.senderId
            val receiverId = transferAmountRequest.receiverId
            val amount = transferAmountRequest.amount
            val requestHash = requestHash(transferAmountRequest)

            // Every transfer borrows its own connection, so transfers run at the same time.
            // When two of them want the same account row, Postgres makes the second one wait.
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    // A concurrent retry waits for the first transaction, then sees the conflict.
                    val inserted = insertIdempotencyKey(connection, idempotencyKey, requestHash)
                    if (inserted == 0) {
                        val stored = loadIdempotencyKey(connection, idempotencyKey)
                            ?: throw IllegalStateException("Idempotency record disappeared")
                        if (stored.requestHash != requestHash) {
                            throw IdempotencyKeyReuseException(
                                "Idempotency-Key was already used for a different transfer"
                            )
                        }
                        connection.commit()
                        return@use stored.toTransferResult()
                    }

                    // Lock both rows, lowest id first, so A->B and B->A cannot deadlock.
                    val accounts = lockAccounts(connection, senderId, receiverId)
                    val sender = accounts[senderId]
                    if (sender == null) {
                        val result = TransferResult(404, "404: Account $senderId not found")
                        saveIdempotencyResult(connection, idempotencyKey, result)
                        connection.commit()
                        return@use result
                    }
                    val receiver = accounts[receiverId]
                    if (receiver == null) {
                        val result = TransferResult(404, "404: Account $receiverId not found")
                        saveIdempotencyResult(connection, idempotencyKey, result)
                        connection.commit()
                        return@use result
                    }

                    if (sender.amount < amount) {
                        val result = TransferResult(
                            422,
                            "422: Account $senderId has ${sender.amount}, cannot send $amount"
                        )
                        saveIdempotencyResult(connection, idempotencyKey, result)
                        connection.commit()
                        return@use result
                    }

                    val newSender = sender.copy(amount = sender.amount - amount)
                    val newReceiver = receiver.copy(amount = receiver.amount + amount)
                    updateAmount(connection, newSender)
                    updateAmount(connection, newReceiver)

                    val response = TransferAmountResponse(
                        senderAccount = newSender,
                        receiverAccount = newReceiver
                    )
                    val result = TransferResult(
                        statusCode = 202,
                        body = Json.encodeToString(response),
                        response = response
                    )
                    saveIdempotencyResult(connection, idempotencyKey, result)

                    // The money and the idempotency result are committed together.
                    connection.commit()
                    result
                } catch (error: Throwable) {
                    connection.rollback()
                    throw error
                }
            }
        }

    private fun insertIdempotencyKey(connection: Connection, key: UUID, requestHash: String): Int =
        connection.prepareStatement(INSERT_KEY).use { statement ->
            statement.setObject(1, key)
            statement.setString(2, requestHash)
            statement.executeUpdate()
        }

    private fun loadIdempotencyKey(connection: Connection, key: UUID): StoredIdempotencyResult? =
        connection.prepareStatement(SELECT_KEY).use { statement ->
            statement.setObject(1, key)
            statement.executeQuery().use { resultSet ->
                if (!resultSet.next()) {
                    null
                } else {
                    StoredIdempotencyResult(
                        requestHash = resultSet.getString("REQUEST_HASH"),
                        statusCode = resultSet.getInt("RESPONSE_STATUS"),
                        body = resultSet.getString("RESPONSE_BODY")
                    )
                }
            }
        }

    private fun saveIdempotencyResult(connection: Connection, key: UUID, result: TransferResult) {
        connection.prepareStatement(SAVE_RESULT).use { statement ->
            statement.setInt(1, result.statusCode)
            statement.setString(2, result.body)
            statement.setObject(3, key)
            statement.executeUpdate()
        }
    }

    private fun requestHash(request: TransferAmountRequest): String {
        val canonicalRequest = "${request.senderId}:${request.receiverId}:${request.amount}"
        return MessageDigest.getInstance("SHA-256")
            .digest(canonicalRequest.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private data class StoredIdempotencyResult(
        val requestHash: String,
        val statusCode: Int,
        val body: String
    ) {
        fun toTransferResult(): TransferResult =
            if (statusCode == 202) {
                TransferResult(statusCode, body, Json.decodeFromString<TransferAmountResponse>(body))
            } else {
                TransferResult(statusCode, body)
            }
    }

    /** Locks the rows of both accounts until commit or rollback. Returns the ones that exist, by id. */
    private fun lockAccounts(connection: Connection, firstId: Int, secondId: Int): Map<Int, Account> =
        connection.prepareStatement(SELECT_ACCOUNTS_FOR_UPDATE).use { statement ->
            statement.setInt(1, firstId)
            statement.setInt(2, secondId)
            statement.executeQuery().use { resultSet ->
                buildMap {
                    while (resultSet.next()) {
                        val id = resultSet.getInt("id")
                        put(id, Account(id, resultSet.getString("name"), resultSet.getLong("amount")))
                    }
                }
            }
        }

    private fun updateAmount(connection: Connection, account: Account) {
        connection.prepareStatement(UPDATE_AMOUNT).use { statement ->
            statement.setLong(1, account.amount)
            statement.setInt(2, account.accountId)
            statement.executeUpdate()
        }
    }

}
