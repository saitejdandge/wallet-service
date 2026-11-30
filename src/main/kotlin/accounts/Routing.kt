package com.ledger.accounts

import com.ledger.setups.connectToPostgres
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import javax.sql.DataSource

fun Application.configureRouting() {
    // postgres.url in the configuration means use postgres, otherwise the embedded H2 database
    val embedded = environment.config.propertyOrNull("postgres.url") == null
    val dataSource: DataSource = connectToPostgres(embedded)
    val accountService = AccountService(AccountRepository(dataSource))
    routing {
        get("/health") {
            call.respondText("Hello, World!")
        }
    }

    routing {
        post("/accounts") {
            val accountToCreate = call.receive<CreateAccountRequest>()
            val response = accountService.createAccount(accountToCreate)
            call.respond(HttpStatusCode.Created, response)
        }

        post("/accounts/transfer") {
            val transferAmountRequest = call.receive<TransferAmountRequest>()
            val idempotencyKey = call.request.headers["Idempotency-Key"]
            val result = accountService.transferAmount(transferAmountRequest, idempotencyKey)
            if (result.response != null) {
                call.respond(HttpStatusCode.fromValue(result.statusCode), result.response)
            } else {
                call.respondText(result.body, status = HttpStatusCode.fromValue(result.statusCode))
            }
        }
    }
}