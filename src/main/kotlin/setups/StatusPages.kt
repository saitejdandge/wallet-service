package com.ledger.setups

import com.ledger.accounts.AccountNotFoundException
import com.ledger.accounts.IdempotencyKeyReuseException
import com.ledger.accounts.InsufficientFundsException
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*

fun Application.configureStatusPages() {
    install(StatusPages) {
        // bad input: a failed require(...) or a body that cannot be read
        exception<IllegalArgumentException> { call, cause ->
            call.respondText(text = "400: ${cause.message}", status = HttpStatusCode.BadRequest)
        }
        exception<BadRequestException> { call, cause ->
            // the reason (e.g. "Amount must be a number") is the innermost cause
            val reason = generateSequence<Throwable>(cause) { it.cause }.last()
            call.respondText(text = "400: ${reason.message}", status = HttpStatusCode.BadRequest)
        }
        exception<AccountNotFoundException> { call, cause ->
            call.respondText(text = "404: ${cause.message}", status = HttpStatusCode.NotFound)
        }
        exception<InsufficientFundsException> { call, cause ->
            call.respondText(text = "422: ${cause.message}", status = HttpStatusCode.UnprocessableEntity)
        }
        exception<IdempotencyKeyReuseException> { call, cause ->
            call.respondText(text = "409: ${cause.message}", status = HttpStatusCode.Conflict)
        }
        exception<Throwable> { call, cause ->
            call.respondText(text = "500: $cause", status = HttpStatusCode.InternalServerError)
        }
    }
}
