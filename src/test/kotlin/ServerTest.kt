package com.ledger

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID
import kotlin.test.*

class ServerTest {

    @Test
    fun `transfer moves money and errors change nothing`() = testApplication {
        configure()
        suspend fun post(url: String, body: String) = client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        suspend fun create(name: String, amount: Int): Int {
            val response = post("/accounts", """{"name":"$name","amount":$amount}""")
            return Regex("\"accountId\":(\\d+)").find(response.bodyAsText())!!.groupValues[1].toInt()
        }
        suspend fun transfer(
            from: Int,
            to: Int,
            amount: String,
            key: String = UUID.randomUUID().toString()
        ) = client.post("/accounts/transfer") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", key)
            setBody("""{"senderId":$from,"receiverId":$to,"amount":$amount}""")
        }

        val a = create("A", 100)
        val b = create("B", 5)

        // A sends 30 to B
        val moved = transfer(a, b, "30")
        assertEquals(HttpStatusCode.Accepted, moved.status)
        assertContains(moved.bodyAsText(), "\"amount\":70")
        assertContains(moved.bodyAsText(), "\"amount\":35")

        // more than A has
        assertEquals(HttpStatusCode.UnprocessableEntity, transfer(a, b, "71").status)
        // unknown receiver, unknown sender
        assertEquals(HttpStatusCode.NotFound, transfer(a, 999999, "1").status)
        assertEquals(HttpStatusCode.NotFound, transfer(999999, b, "1").status)
        // same account, zero, negative, a decimal
        assertEquals(HttpStatusCode.BadRequest, transfer(a, a, "1").status)
        assertEquals(HttpStatusCode.BadRequest, transfer(a, b, "0").status)
        assertEquals(HttpStatusCode.BadRequest, transfer(a, b, "-1").status)
        assertEquals(HttpStatusCode.BadRequest, transfer(a, b, "1.5").status)

        // none of the failures changed anything: A can still send exactly 70, leaving 0
        val all = transfer(a, b, "70")
        assertEquals(HttpStatusCode.Accepted, all.status)
        assertContains(all.bodyAsText(), "\"amount\":0")
        assertContains(all.bodyAsText(), "\"amount\":105")
    }

    @Test
    fun `many transfers at the same time lose no money`() = testApplication {
        configure()
        suspend fun post(url: String, body: String) = client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        suspend fun create(name: String, amount: Int): Int {
            val response = post("/accounts", """{"name":"$name","amount":$amount}""")
            return Regex("\"accountId\":(\\d+)").find(response.bodyAsText())!!.groupValues[1].toInt()
        }
        suspend fun transfer(
            from: Int,
            to: Int,
            amount: Int,
            key: String = UUID.randomUUID().toString()
        ) = client.post("/accounts/transfer") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", key)
            setBody("""{"senderId":$from,"receiverId":$to,"amount":$amount}""")
        }

        // A -> B and B -> A at the same time: no deadlock, no lost update
        val a = create("A", 1000)
        val b = create("B", 1000)
        val results = coroutineScope {
            (1..50).map { async { transfer(a, b, 5) } } + (1..50).map { async { transfer(b, a, 3) } }
        }.awaitAll()
        assertTrue(results.all { it.status == HttpStatusCode.Accepted })
        // A: 1000 - 50*5 + 50*3 = 900, B: 1100. One more transfer of 1 shows the totals.
        val check = transfer(a, b, 1).bodyAsText()
        assertContains(check, "\"amount\":899")
        assertContains(check, "\"amount\":1101")

        // 50 transfers of 5 from an account that has 100: exactly 20 succeed, the rest are refused
        val sender = create("Sender", 100)
        val receiver = create("Receiver", 0)
        val overspend = coroutineScope {
            (1..50).map { async { transfer(sender, receiver, 5).status } }
        }.awaitAll()
        assertEquals(20, overspend.count { it == HttpStatusCode.Accepted })
        assertEquals(30, overspend.count { it == HttpStatusCode.UnprocessableEntity })
        assertContains(transfer(receiver, sender, 100).bodyAsText(), "\"amount\":100")
    }

    @Test
    fun `same key transfers once and rejects a different request`() = testApplication {
        configure()
        suspend fun create(name: String, amount: Int): Int {
            val response = client.post("/accounts") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"$name","amount":$amount}""")
            }
            return Regex("\"accountId\":(\\d+)").find(response.bodyAsText())!!.groupValues[1].toInt()
        }
        suspend fun transfer(from: Int, to: Int, amount: Int, key: String) =
            client.post("/accounts/transfer") {
                contentType(ContentType.Application.Json)
                header("Idempotency-Key", key)
                setBody("""{"senderId":$from,"receiverId":$to,"amount":$amount}""")
            }

        val sender = create("Idempotency sender", 100)
        val receiver = create("Idempotency receiver", 0)
        val key = UUID.randomUUID().toString()

        val first = transfer(sender, receiver, 10, key)
        val retry = transfer(sender, receiver, 10, key)
        assertEquals(HttpStatusCode.Accepted, first.status)
        assertEquals(first.bodyAsText(), retry.bodyAsText())

        val changedRequest = transfer(sender, receiver, 20, key)
        assertEquals(HttpStatusCode.Conflict, changedRequest.status)
        assertContains(transfer(sender, receiver, 90, UUID.randomUUID().toString()).bodyAsText(), "\"amount\":0")
    }

    @Test
    fun `concurrent requests with the same key move money once`() = testApplication {
        configure()
        suspend fun create(name: String, amount: Int): Int {
            val response = client.post("/accounts") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"$name","amount":$amount}""")
            }
            return Regex("\"accountId\":(\\d+)").find(response.bodyAsText())!!.groupValues[1].toInt()
        }
        suspend fun transfer(from: Int, to: Int, amount: Int, key: String) =
            client.post("/accounts/transfer") {
                contentType(ContentType.Application.Json)
                header("Idempotency-Key", key)
                setBody("""{"senderId":$from,"receiverId":$to,"amount":$amount}""")
            }

        val sender = create("Concurrent sender", 100)
        val receiver = create("Concurrent receiver", 0)
        val key = UUID.randomUUID().toString()
        val results = coroutineScope {
            (1..20).map { async { transfer(sender, receiver, 5, key) } }
        }.awaitAll()

        assertTrue(results.all { it.status == HttpStatusCode.Accepted })
        assertEquals(1, results.map { it.bodyAsText() }.distinct().size)
        assertContains(transfer(sender, receiver, 95, UUID.randomUUID().toString()).bodyAsText(), "\"amount\":0")
    }

    @Test
    fun `create account only accepts whole numbers`() = testApplication {
        configure()
        suspend fun create(body: String) = client.post("/accounts") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val ok = create("""{"name":"Saitej","amount":1921}""")
        assertEquals(HttpStatusCode.Created, ok.status)
        assertContains(ok.bodyAsText(), "\"amount\":1921")
        assertEquals(HttpStatusCode.Created, create("""{"name":"Zero","amount":0}""").status)

        // a decimal, negative, blank name, missing amount
        assertEquals(HttpStatusCode.BadRequest, create("""{"name":"B","amount":19.21}""").status)
        assertEquals(HttpStatusCode.BadRequest, create("""{"name":"B","amount":-1}""").status)
        assertEquals(HttpStatusCode.BadRequest, create("""{"name":" ","amount":1}""").status)
        assertEquals(HttpStatusCode.BadRequest, create("""{"name":"B"}""").status)
    }

    @Test
    fun `test root endpoint`() = testApplication {
        // loads default configuration
        configure()
        // verify the health endpoint returns 200
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

}
