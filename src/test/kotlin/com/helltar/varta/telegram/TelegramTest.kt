package com.helltar.varta.telegram

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class TelegramTest {

    private fun answering(status: Int, body: String) = withApi({ status to body }) { it.send("<b>hi</b>") }

    @Test
    fun `a 200 is a delivery`() {
        var request = ""

        val outcome = withApi({ request = it; 200 to """{"ok":true}""" }) { it.send("<b>hi</b>") }

        assertEquals(Delivery.Delivered, outcome)
        assertContains(request, "chat_id=42&text=%3Cb%3Ehi%3C%2Fb%3E&parse_mode=HTML")
    }

    @Test
    fun `a message telegram cannot parse is refused for good`() {
        val body = """{"ok":false,"error_code":400,"description":"Bad Request: can't parse entities: Unsupported start tag"}"""

        assertEquals(Delivery.Refused, answering(400, body))
    }

    @Test
    fun `a chat nobody has opened yet is worth another attempt`() {
        val body = """{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}"""

        assertEquals(Delivery.Failed(), answering(400, body))
    }

    @Test
    fun `a rate limit carries the wait it asks for`() {
        val body = """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":35}}"""

        assertEquals(Delivery.Failed(35.seconds), answering(429, body))
    }

    @Test
    fun `an answer that is not json is a failure like any other`() {
        assertEquals(Delivery.Failed(), answering(502, "<html>Bad Gateway</html>"))
    }

    @Test
    fun `a body that never ends does not hold the watcher`() {
        val release = CountDownLatch(1)

        withServer({ exchange ->
            exchange.sendResponseHeaders(200, 100)
            exchange.responseBody.write('{'.code)
            exchange.responseBody.flush()
            release.await()
        }) { address ->
            val took = measureTime {
                assertEquals(Delivery.Failed(), Telegram("1:a", "42", address, timeout = 300.milliseconds).send("hi"))
            }

            release.countDown()
            assertEquals(true, took < 5.seconds, "took $took")
        }
    }

    private fun withApi(answer: (String) -> Pair<Int, String>, test: (Telegram) -> Delivery): Delivery =
        withServer({ exchange ->
            val (status, body) = answer(exchange.requestBody.readBytes().decodeToString())
            val bytes = body.toByteArray()

            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
        }) { address -> test(Telegram("1:a", "42", address)) }

    private fun <T> withServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit, test: (String) -> T): T {
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

        server.executor = executor
        server.createContext("/") { exchange -> exchange.use { runCatching { handler(exchange) } } }
        server.start()

        return try {
            test("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
