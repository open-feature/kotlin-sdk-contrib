@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.ChangeDetection
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents.EventDetails
import dev.openfeature.kotlin.sdk.exceptions.OpenFeatureError
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.toHttpDate
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

private val POLLING = 10.minutes
private const val SSE_A = "https://sse.example.com/a"
private const val SSE_B = "https://sse.example.com/b"
private val CTX_A = ImmutableContext(targetingKey = "user-a")
private val CTX_B = ImmutableContext(targetingKey = "user-b")

private fun refetchEvent(
    etag: String? = null,
    lastModified: Long? = null,
) = buildString {
    append("""{"type":"refetchEvaluation"""")
    etag?.let { append(""","etag":"$it"""") }
    lastModified?.let { append(""","lastModified":$it""") }
    append("}")
}

private fun payload(
    value: String,
    vararg sseUrls: String,
) = buildString {
    append("""{"flags":[{"key":"flag","value":"$value","reason":"STATIC"}]""")
    if (sseUrls.isNotEmpty()) {
        append(""","eventStreams":[""")
        append(sseUrls.joinToString(",") { """{"type":"sse","url":"$it"}""" })
        append("]")
    }
    append("}")
}

private val HttpRequestData.flagConfigEtag get() = url.parameters["flagConfigEtag"]
private val HttpRequestData.flagConfigLastModified get() = url.parameters["flagConfigLastModified"]

class OfrepProviderSseTest {
    private val fake = FakeSse()

    /** answers [bodies] in order, repeating the last */
    private fun TestScope.engine(vararg bodies: String): MockEngine {
        var i = 0
        return mockEngine { respondJson(bodies[minOf(i++, bodies.lastIndex)]) }
    }

    private suspend fun TestScope.withProvider(
        engine: MockEngine,
        activity: Flow<Boolean> = flowOf(true),
        changeDetection: ChangeDetection = ChangeDetection.SSE,
        body: suspend TestScope.(OfrepProvider) -> Unit,
    ) {
        val provider =
            OfrepProvider(
                OfrepOptions(
                    endpoint = FAKE_ENDPOINT,
                    httpClientEngine = engine,
                    pollingInterval = POLLING,
                    pollingDispatcher = StandardTestDispatcher(testScheduler),
                    changeDetection = changeDetection,
                ),
                fake.transport,
                activity,
                testScheduler.timeSource,
            )
        try {
            provider.initialize(CTX_A)
            runCurrent()
            body(provider)
        } finally {
            provider.shutdown()
        }
    }

    private fun OfrepProvider.flag() = getStringEvaluation("flag", "default", null).value

    private fun TestScope.events(provider: OfrepProvider): List<OpenFeatureProviderEvents> {
        val events = mutableListOf<OpenFeatureProviderEvents>()
        backgroundScope.launch { provider.observe().collect { events += it } }
        runCurrent()
        events.clear() // drop the replayed event
        return events
    }

    @Test
    fun `should refetch with SSE metadata as query params only for the SSE triggered request`() =
        runTest {
            val engine = engine(payload("v1", SSE_A), payload("v2", SSE_A))
            withProvider(engine) { provider ->
                fake.send(SSE_A, refetchEvent(etag = "\\\"abc\\\"", lastModified = 1771622898))
                advanceTimeBy(100.milliseconds)
                assertEquals(2, engine.requestHistory.size)
                val sseRequest = engine.requestHistory[1]
                assertEquals("\"abc\"", sseRequest.flagConfigEtag)
                assertEquals("1771622898", sseRequest.flagConfigLastModified)
                assertEquals("v2", provider.flag())

                provider.onContextSet(CTX_A, CTX_B)
                assertEquals(3, engine.requestHistory.size)
                assertNull(engine.requestHistory[2].flagConfigEtag)
                assertNull(engine.requestHistory[2].flagConfigLastModified)
            }
        }

    @Test
    fun `should ignore unknown and malformed events`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine) {
                fake.send(SSE_A, """{"type":"futureEvent"}""")
                fake.send(SSE_A, "{not json")
                fake.send(SSE_A, """{"etag":"missing-type"}""")
                advanceTimeBy(1.seconds)
                assertEquals(1, engine.requestHistory.size)

                fake.send(SSE_A, refetchEvent())
                advanceTimeBy(100.milliseconds)
                assertEquals(2, engine.requestHistory.size, "the stream must still work after bad events")
            }
        }

    @Test
    fun `should coalesce a burst of events into one request with the newest etag`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine) {
                repeat(5) {
                    fake.send(SSE_A, refetchEvent(etag = "e$it"))
                    advanceTimeBy(5.milliseconds)
                }
                advanceTimeBy(100.milliseconds)
                assertEquals(2, engine.requestHistory.size)
                assertEquals("e4", engine.requestHistory[1].flagConfigEtag)
            }
        }

    @Test
    fun `should keep consuming events after a failed refetch`() =
        runTest {
            var i = 0
            val engine =
                mockEngine {
                    when (i++) {
                        1 -> respondJson("", HttpStatusCode.InternalServerError)
                        else -> respondJson(payload("v$i", SSE_A))
                    }
                }
            withProvider(engine) { provider ->
                val events = events(provider)
                fake.send(SSE_A, refetchEvent())
                advanceTimeBy(100.milliseconds)
                assertTrue(events.last() is OpenFeatureProviderEvents.ProviderStale)

                fake.send(SSE_A, refetchEvent())
                advanceTimeBy(100.milliseconds)
                assertEquals(3, engine.requestHistory.size)
                assertEquals("v3", provider.flag())
                assertTrue(events[events.size - 2] is OpenFeatureProviderEvents.ProviderReady, "recovered after the failure: $events")
                assertTrue(events.last() is OpenFeatureProviderEvents.ProviderConfigurationChanged, "$events")
            }
        }

    @Test
    fun `should reuse or replace or close connections on context change`() =
        runTest {
            val engine = engine(payload("v1", SSE_A), payload("v2", SSE_A), payload("v3", SSE_B), payload("v4"))
            withProvider(engine) { provider ->
                assertEquals(listOf(SSE_A), fake.calls)

                provider.onContextSet(CTX_A, CTX_B)
                runCurrent()
                assertEquals(listOf(SSE_A), fake.calls, "same URL set: connection reused")

                provider.onContextSet(CTX_B, CTX_A)
                runCurrent()
                assertEquals(listOf(SSE_A, SSE_B), fake.calls, "new URL set: reconnect")

                provider.onContextSet(CTX_A, CTX_B)
                runCurrent()
                assertEquals(4, engine.requestHistory.size)
                advanceTimeBy(POLLING + 1.milliseconds)
                assertEquals(5, engine.requestHistory.size, "no eventStreams: polling resumes")
                assertEquals(listOf(SSE_A, SSE_B), fake.calls)
            }
        }

    @Test
    fun `should keep a healthy stream when another one fails and resume polling`() =
        runTest {
            fake.failing += SSE_B
            val engine = engine(payload("v1", SSE_A, SSE_B))
            withProvider(engine) {
                fake.send(SSE_A, refetchEvent(etag = "from-a"))
                advanceTimeBy(100.milliseconds)
                assertEquals(2, engine.requestHistory.size)
                assertEquals("from-a", engine.requestHistory[1].flagConfigEtag)

                advanceTimeBy(POLLING)
                assertEquals(3, engine.requestHistory.size, "not all streams connected: polling resumes")
                assertNull(engine.requestHistory[2].flagConfigEtag)
                assertTrue(fake.calls.count { it == SSE_B } > 1, "the failing stream keeps retrying")
            }
        }

    @Test
    fun `should refetch without metadata after a reconnect`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine) {
                fake.end(SSE_A)
                runCurrent()
                assertEquals(1, engine.requestHistory.size)

                advanceTimeBy(1.seconds + 100.milliseconds)
                assertEquals(listOf(SSE_A, SSE_A), fake.calls)
                assertEquals(2, engine.requestHistory.size)
                assertNull(engine.requestHistory[1].flagConfigEtag)
                assertNull(engine.requestHistory[1].flagConfigLastModified)
            }
        }

    @Test
    fun `should skip polling while connected and emit configuration changed on update`() =
        runTest {
            val engine = engine(payload("v1", SSE_A), payload("v2", SSE_A))
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING * 3)
                assertEquals(1, engine.requestHistory.size)

                fake.send(SSE_A, refetchEvent())
                advanceTimeBy(100.milliseconds)
                assertEquals("v2", provider.flag())
                assertEquals(
                    listOf(OpenFeatureProviderEvents.ProviderConfigurationChanged(EventDetails(flagsChanged = setOf("flag")))),
                    events.toList(),
                )
            }
        }

    @Test
    fun `should not send empty SSE metadata`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine) {
                fake.send(SSE_A, """{"type":"refetchEvaluation","etag":"","lastModified":""}""")
                advanceTimeBy(100.milliseconds)
                assertEquals(2, engine.requestHistory.size)
                assertNull(engine.requestHistory[1].flagConfigEtag)
                assertNull(engine.requestHistory[1].flagConfigLastModified)
            }
        }

    @Test
    fun `should reconnect SSE after shutdown and initialize again`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine) { provider ->
                provider.shutdown()
                provider.initialize(CTX_A)
                runCurrent()
                assertEquals(listOf(SSE_A, SSE_A), fake.calls)

                fake.send(SSE_A, refetchEvent(etag = "after-restart"))
                advanceTimeBy(100.milliseconds)
                assertEquals("after-restart", engine.requestHistory.last().flagConfigEtag)
            }
        }

    @Test
    fun `should not send requests after shutdown`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine) { provider ->
                provider.shutdown()
                fake.send(SSE_A, refetchEvent())
                fake.end(SSE_A)
                advanceTimeBy(POLLING * 2)
                assertEquals(1, engine.requestHistory.size)
                assertEquals(listOf(SSE_A), fake.calls)
            }
        }

    @Test
    fun `should close streams and pause polling after inactivity and refetch without etag on resume`() =
        runTest {
            val engine =
                mockEngine {
                    respondJson(payload("v1", SSE_A), additionalHeaders = headersOf(HttpHeaders.ETag, "\"e1\""))
                }
            val activity = MutableStateFlow(true)
            withProvider(engine, activity) { provider ->
                assertEquals(listOf(SSE_A), fake.calls)
                activity.value = false
                advanceTimeBy(121.seconds)
                fake.end(SSE_A) // a live stream would reconnect, a closed one doesn't
                advanceTimeBy(POLLING * 2)
                assertEquals(1, engine.requestHistory.size, "no polling while inactive")
                assertEquals(listOf(SSE_A), fake.calls)

                activity.value = true
                runCurrent()
                assertEquals(2, engine.requestHistory.size)
                assertNull(engine.requestHistory[1].headers[HttpHeaders.IfNoneMatch])
                assertNull(engine.requestHistory[1].flagConfigEtag)
                assertEquals(listOf(SSE_A, SSE_A), fake.calls)
            }
        }

    @Test
    fun `should not refetch on foreground while connected and refetch without etag after the server inactivity delay`() =
        runTest {
            val engine =
                mockEngine {
                    respondJson(
                        """{"flags":[],"eventStreams":[{"type":"sse","url":"$SSE_A","inactivityDelaySec":5}]}""",
                        additionalHeaders = headersOf(HttpHeaders.ETag, "\"e1\""),
                    )
                }
            val activity = MutableStateFlow(true)
            withProvider(engine, activity) { provider ->
                activity.value = false
                advanceTimeBy(4.seconds)
                activity.value = true
                runCurrent()
                assertEquals(1, engine.requestHistory.size, "the stream is still connected")
                assertEquals(listOf(SSE_A), fake.calls)

                activity.value = false
                advanceTimeBy(6.seconds)
                activity.value = true
                runCurrent()
                assertEquals(2, engine.requestHistory.size)
                assertNull(engine.requestHistory[1].headers[HttpHeaders.IfNoneMatch])
                assertEquals(listOf(SSE_A, SSE_A), fake.calls)
            }
        }

    @Test
    fun `should refetch with the etag on foreground without streams`() =
        runTest {
            val engine =
                mockEngine { respondJson(payload("v1"), additionalHeaders = headersOf(HttpHeaders.ETag, "\"e1\"")) }
            val activity = MutableStateFlow(true)
            withProvider(engine, activity) { provider ->
                activity.value = false
                advanceTimeBy(1.seconds)
                activity.value = true
                runCurrent()

                assertEquals(2, engine.requestHistory.size)
                assertEquals("\"e1\"", engine.requestHistory[1].headers[HttpHeaders.IfNoneMatch])
            }
        }

    @Test
    fun `should not reconnect when a context change finishes after shutdown`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        delay(100.milliseconds)
                        respondJson(payload("v2", SSE_B))
                    } else {
                        respondJson(payload("v1", SSE_A))
                    }
                }
            withProvider(engine) { provider ->
                val contextChange = backgroundScope.launch { provider.onContextSet(CTX_A, CTX_B) }
                runCurrent()
                provider.shutdown()
                advanceTimeBy(1.minutes)

                assertTrue(contextChange.isCompleted)
                assertEquals(listOf(SSE_A), fake.calls)
                assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
            }
        }

    @OptIn(ExperimentalTime::class)
    @Test
    fun `should not request before Retry-After and refetch once it passes`() =
        runTest {
            val in60s = Clock.System.now().toEpochMilliseconds() + 60_000
            val retryAfters =
                listOf(
                    "60",
                    GMTDate(in60s).toHttpDate(),
                    kotlin.time.Instant
                        .fromEpochMilliseconds(in60s)
                        .toString(),
                )
            for (retryAfter in retryAfters) {
                var i = 0
                val engine =
                    mockEngine {
                        when (i++) {
                            1 -> respondJson("{}", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, retryAfter))
                            else -> respondJson(payload("v$i", SSE_A))
                        }
                    }
                withProvider(engine) { provider ->
                    val events = events(provider)
                    fake.send(SSE_A, refetchEvent())
                    advanceTimeBy(100.milliseconds)
                    assertTrue(events.last() is OpenFeatureProviderEvents.ProviderStale, "$retryAfter: $events")

                    fake.send(SSE_A, refetchEvent())
                    advanceTimeBy(30.seconds)
                    assertEquals(2, engine.requestHistory.size, "$retryAfter: no request inside the window")

                    advanceTimeBy(31.seconds)
                    assertEquals(3, engine.requestHistory.size, "$retryAfter: retried after the window")
                    assertTrue(events[events.size - 2] is OpenFeatureProviderEvents.ProviderReady, "$retryAfter: $events")
                    assertTrue(events.last() is OpenFeatureProviderEvents.ProviderConfigurationChanged, "$retryAfter: $events")
                }
            }
        }

    @Test
    fun `should poll and ignore streams with polling change detection`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            withProvider(engine, changeDetection = ChangeDetection.POLLING) { provider ->
                advanceTimeBy(POLLING + 1.milliseconds)

                assertEquals(emptyList(), fake.calls)
                assertEquals(2, engine.requestHistory.size)
            }
        }

    @Test
    fun `should not refresh in the background with no change detection`() =
        runTest {
            val engine = engine(payload("v1", SSE_A))
            val activity = MutableStateFlow(true)
            withProvider(engine, activity, ChangeDetection.NONE) { provider ->
                activity.value = false
                advanceTimeBy(1.seconds)
                activity.value = true
                advanceTimeBy(POLLING * 2)

                assertEquals(emptyList(), fake.calls)
                assertEquals(1, engine.requestHistory.size)
            }
        }
}
