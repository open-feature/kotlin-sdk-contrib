@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.EventStream
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.EventStreamEndpoint
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.RefetchMetadata
import io.ktor.http.Url
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val URL_A = "https://sse.example.com/a?token=secret"

class SseManagerTest {
    private fun TestScope.manager(fake: FakeSse) =
        SseManager(StandardTestDispatcher(testScheduler), Url("http://localhost:1031/base/"), fake.transport)

    @Test
    fun `should resolve url and endpoint with or without origin and ignore unknown types`() =
        runTest {
            val fake = FakeSse()
            val manager = manager(fake)
            manager.connect(
                listOf(
                    EventStream(type = "sse", url = URL_A),
                    EventStream(type = "sse", endpoint = EventStreamEndpoint("/sse?c=1", "https://proxy.example.com")),
                    EventStream(type = "sse", endpoint = EventStreamEndpoint("/events")),
                    EventStream(
                        type = "sse",
                        endpoint = EventStreamEndpoint("relative?x=1", "https://other.example.com"),
                    ),
                    EventStream(type = "websocket", url = "wss://ignored.example.com"),
                    EventStream(type = "sse"),
                ),
            )
            runCurrent()
            assertEquals(
                setOf(
                    URL_A,
                    "https://proxy.example.com/sse?c=1",
                    "http://localhost:1031/events",
                    "https://other.example.com/relative?x=1",
                ),
                fake.calls.toSet(),
            )
            assertTrue(manager.isConnected)
            manager.close()
        }

    @Test
    fun `should parse refetch events and ignore unknown or malformed ones`() =
        runTest {
            val fake = FakeSse()
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()

            fake.send(URL_A, """{"type":"somethingElse"}""")
            fake.send(URL_A, "not json")
            runCurrent()
            assertNull(manager.refetches.tryReceive().getOrNull())

            fake.send(URL_A, """{"type":"refetchEvaluation","etag":"\"e1\"","lastModified":1771622898,"extra":1}""")
            runCurrent()
            assertEquals(RefetchMetadata("\"e1\"", "1771622898"), manager.refetches.tryReceive().getOrNull())

            fake.send(URL_A, """{"type":"refetchEvaluation","lastModified":"2026-02-20T21:28:18Z"}""")
            runCurrent()
            assertEquals(RefetchMetadata(null, "2026-02-20T21:28:18Z"), manager.refetches.tryReceive().getOrNull())
            manager.close()
        }

    @Test
    fun `should reconnect with backoff and request a refetch without metadata`() =
        runTest {
            val fake = FakeSse()
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()
            assertNull(manager.refetches.tryReceive().getOrNull(), "no refetch on the first connection")

            fake.failing += URL_A
            fake.end(URL_A)
            runCurrent()
            assertFalse(manager.isConnected)
            advanceTimeBy(1.seconds + 1.milliseconds) // attempt 2 fails
            assertEquals(2, fake.calls.size)
            fake.failing.clear()
            advanceTimeBy(1.seconds) // backoff is now 2s: no attempt yet
            assertEquals(2, fake.calls.size)
            advanceTimeBy(1.seconds + 1.milliseconds)
            assertEquals(3, fake.calls.size)
            assertTrue(manager.isConnected)
            assertEquals(RefetchMetadata(null, null), manager.refetches.tryReceive().getOrNull())
            manager.close()
        }

    @Test
    fun `should keep backing off when the server closes streams without sending a message`() =
        runTest {
            val fake = FakeSse()
            fake.closing += URL_A
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent() // attempts at 0s then 1s, 3s, 7s
            advanceTimeBy(6.seconds)
            assertEquals(3, fake.calls.size)
            advanceTimeBy(1.seconds + 1.milliseconds)
            assertEquals(4, fake.calls.size)
            manager.close()
        }

    @Test
    fun `should reset the backoff once a message was received`() =
        runTest {
            val fake = FakeSse()
            fake.failing += URL_A
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent() // fails at 0s and 1s, next attempt at 3s with a 4s backoff
            advanceTimeBy(1.seconds + 500.milliseconds)
            fake.failing.clear()
            advanceTimeBy(1.seconds + 501.milliseconds)
            assertEquals(3, fake.calls.size)
            fake.send(URL_A, "anything")
            fake.end(URL_A)
            advanceTimeBy(1.seconds + 1.milliseconds)
            assertEquals(4, fake.calls.size, "backoff reset to 1s")
            manager.close()
        }

    @Test
    fun `should connect again after close`() =
        runTest {
            val fake = FakeSse()
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()
            manager.close()
            assertFalse(manager.isConnected)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()
            assertTrue(manager.isConnected)
            assertEquals(2, fake.calls.size)
            manager.close()
        }

    @Test
    fun `should disconnect when no stream is given`() =
        runTest {
            val fake = FakeSse()
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()
            assertTrue(manager.isConnected)
            manager.connect(emptyList())
            runCurrent()
            assertFalse(manager.isConnected)
            advanceTimeBy(5.seconds)
            assertEquals(1, fake.calls.size)
            manager.close()
        }

    @Test
    fun `should send the last event id when reconnecting`() =
        runTest {
            val fake = FakeSse()
            val manager = manager(fake)
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()
            fake.send(URL_A, """{"type":"refetchEvaluation"}""", id = "evt-1")
            fake.send(URL_A, """{"type":"refetchEvaluation"}""")
            runCurrent()
            fake.end(URL_A)
            advanceTimeBy(2.seconds)

            assertEquals(listOf(null, "evt-1"), fake.lastEventIds)
            manager.close()
        }

    @Test
    fun `should use a custom parser and read a null lastModified as absent`() =
        runTest {
            val fake = FakeSse()
            val unwrap = Json { ignoreUnknownKeys = true }
            val manager =
                SseManager(StandardTestDispatcher(testScheduler), Url("http://localhost:1031/base/"), fake.transport) { data ->
                    defaultSseEventParser(
                        unwrap
                            .parseToJsonElement(data)
                            .jsonObject
                            .getValue("data")
                            .toString(),
                    )
                }
            manager.connect(listOf(EventStream(type = "sse", url = URL_A)))
            runCurrent()
            fake.send(URL_A, """{"data":{"type":"refetchEvaluation","etag":"e9","lastModified":null}}""")
            runCurrent()

            assertEquals(RefetchMetadata("e9", null), manager.refetches.tryReceive().getOrNull())
            manager.close()
        }
}
