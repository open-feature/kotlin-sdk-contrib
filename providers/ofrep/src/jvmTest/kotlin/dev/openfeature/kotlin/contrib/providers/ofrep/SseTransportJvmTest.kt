package dev.openfeature.kotlin.contrib.providers.ofrep

import com.sun.net.httpserver.HttpServer
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.sdk.ImmutableContext
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** end to end: real Ktor CIO client and SSE plugin against a local JDK HTTP server */
class SseTransportJvmTest {
    @Test
    fun `should parse a multi-line SSE event and refetch without sending the OFREP headers to the SSE URL`() {
        val bulkQueries = LinkedBlockingQueue<String>()
        val sseAuthHeaders = LinkedBlockingQueue<String>()
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/ofrep/v1/evaluate/flags") { exchange ->
            bulkQueries += exchange.requestURI.rawQuery ?: ""
            val body =
                """{"flags":[{"key":"flag","value":"v"}],"eventStreams":[{"type":"sse","endpoint":{"requestUri":"/sse"}}]}"""
                    .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/sse") { exchange ->
            sseAuthHeaders += exchange.requestHeaders.getFirst("X-Api-Key") ?: "<none>"
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                out.write("event: message\ndata: {\"type\":\"refetchEvaluation\",\ndata: \"etag\":\"e1\"}\n\n".toByteArray())
                out.flush()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        server.start()

        val provider =
            OfrepProvider(
                OfrepOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}/",
                    headers = mapOf("X-Api-Key" to "secret"),
                ),
            )
        try {
            runBlocking { provider.initialize(ImmutableContext(targetingKey = "user")) }
            assertEquals("", bulkQueries.poll(5, TimeUnit.SECONDS))
            assertEquals("flagConfigEtag=e1", bulkQueries.poll(10, TimeUnit.SECONDS), "SSE triggered refetch")
            assertEquals("<none>", assertNotNull(sseAuthHeaders.poll(1, TimeUnit.SECONDS)))
            assertNull(bulkQueries.poll(200, TimeUnit.MILLISECONDS))
        } finally {
            provider.shutdown()
            release.countDown()
            server.stop(0)
        }
    }
}
