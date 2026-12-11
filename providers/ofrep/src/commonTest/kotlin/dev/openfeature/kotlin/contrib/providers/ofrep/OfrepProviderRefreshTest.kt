@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.Value
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents.EventDetails
import dev.openfeature.kotlin.sdk.exceptions.ErrorCode
import dev.openfeature.kotlin.sdk.exceptions.OpenFeatureError
import io.ktor.client.engine.mock.MockEngine
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private val POLLING = 10.minutes
private val CTX_A = ImmutableContext(targetingKey = "user-a")
private val CTX_B = ImmutableContext(targetingKey = "user-b")
private val CTX_A_PRO = ImmutableContext(targetingKey = "user-a", attributes = mapOf("plan" to Value.String("pro")))

private fun payload(value: String) = """{"flags":[{"key":"flag","value":"$value","reason":"STATIC"}]}"""

class OfrepProviderRefreshTest {
    private suspend fun TestScope.withProvider(
        engine: MockEngine,
        body: suspend TestScope.(OfrepProvider) -> Unit,
    ) {
        val provider =
            OfrepProvider(
                OfrepOptions(
                    endpoint = FAKE_ENDPOINT,
                    httpClientEngine = engine,
                    pollingInterval = POLLING,
                    pollingDispatcher = StandardTestDispatcher(testScheduler),
                ),
            )
        try {
            provider.initialize(CTX_A)
            runCurrent()
            body(provider)
        } finally {
            provider.shutdown()
        }
    }

    private fun TestScope.events(provider: OfrepProvider): List<OpenFeatureProviderEvents> {
        val events = mutableListOf<OpenFeatureProviderEvents>()
        backgroundScope.launch { provider.observe().collect { events += it } }
        runCurrent()
        events.clear() // drop the replayed event
        return events
    }

    private fun OfrepProvider.flag() = getStringEvaluation("flag", "default", null).value

    @Test
    fun `should not let an in-flight poll for the old context overwrite the new context`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-a")) {
                        delay(100.milliseconds)
                        respondJson(payload("for-a"))
                    } else {
                        respondJson(payload("for-b"))
                    }
                }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING + 50.milliseconds) // the poll for user-a is now in flight
                provider.onContextSet(CTX_A, CTX_B)
                advanceTimeBy(1.minutes)

                assertEquals("for-b", provider.flag())
            }
        }

    @Test
    fun `should not send If-None-Match on context change`() =
        runTest {
            val engine =
                mockEngine {
                    respondJson(payload("v1"), additionalHeaders = headersOf(HttpHeaders.ETag, "\"etag-a\""))
                }
            withProvider(engine) { provider ->
                provider.onContextSet(CTX_A, CTX_B)
                assertEquals(2, engine.requestHistory.size)
                assertNull(engine.requestHistory[1].headers[HttpHeaders.IfNoneMatch])

                advanceTimeBy(POLLING + 1.milliseconds)
                assertEquals("\"etag-a\"", engine.requestHistory[2].headers[HttpHeaders.IfNoneMatch])
            }
        }

    @Test
    fun `should not send the old context etag after a failed context change`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        respondJson("{}", status = HttpStatusCode.InternalServerError)
                    } else {
                        respondJson(payload("v1"), additionalHeaders = headersOf(HttpHeaders.ETag, "\"etag-a\""))
                    }
                }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_B) }
                advanceTimeBy(POLLING + 1.milliseconds)

                assertEquals(3, engine.requestHistory.size)
                assertNull(engine.requestHistory[2].headers[HttpHeaders.IfNoneMatch])
            }
        }

    @Test
    fun `should not emit an error when a queued context change is cancelled`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-a")) delay(100.milliseconds)
                    respondJson(payload("v1"))
                }
            withProvider(engine) { provider ->
                val events = mutableListOf<OpenFeatureProviderEvents>()
                backgroundScope.launch { provider.observe().toList(events) }
                advanceTimeBy(POLLING + 50.milliseconds) // a poll is in flight
                val contextChange = launch { provider.onContextSet(CTX_A, CTX_B) }
                runCurrent()
                contextChange.cancel()
                advanceTimeBy(1.minutes)

                assertTrue(events.none { it is OpenFeatureProviderEvents.ProviderError }, "events: $events")
            }
        }

    @Test
    fun `should not let a hung poll block a context change`() =
        runTest {
            var calls = 0
            val engine =
                mockEngine { req ->
                    if (calls++ == 1) delay(1.hours)
                    respondJson(payload(if (req.bodyText.contains("user-a")) "for-a" else "for-b"))
                }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING + 1.milliseconds) // the poll for user-a hangs
                provider.onContextSet(CTX_A, CTX_B)

                assertEquals("for-b", provider.flag())
            }
        }

    @Test
    fun `should time out a hung request`() =
        runTest {
            val engine =
                mockEngine {
                    delay(1.hours)
                    respondJson(payload("v1"))
                }
            val events = mutableListOf<OpenFeatureProviderEvents>()
            withProvider(engine) { provider ->
                provider.observe().take(1).toList(events)
            }
            assertTrue(events.single() is OpenFeatureProviderEvents.ProviderError, "events: $events")
        }

    @Test
    fun `should not report ready from a 304 for an outdated context`() =
        runTest {
            var userACalls = 0
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        respondJson("{}", status = HttpStatusCode.InternalServerError)
                    } else {
                        when (userACalls++) {
                            0 -> respondJson(payload("v1"), additionalHeaders = headersOf(HttpHeaders.ETag, "\"etag-a\""))
                            1 -> respondJson("{}", status = HttpStatusCode.InternalServerError)
                            else -> {
                                delay(100.milliseconds)
                                respondJson("", status = HttpStatusCode.NotModified)
                            }
                        }
                    }
                }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING + 1.milliseconds) // poll fails: stale
                advanceTimeBy(POLLING) // the next poll for user-a is in flight
                assertFails { provider.onContextSet(CTX_A, CTX_B) }
                val events = mutableListOf<OpenFeatureProviderEvents>()
                backgroundScope.launch { provider.observe().toList(events) }
                runCurrent()
                events.clear() // drop the replayed event
                advanceTimeBy(1.minutes)

                assertTrue(events.none { it is OpenFeatureProviderEvents.ProviderReady }, "events: $events")
            }
        }

    @Test
    fun `should keep polling after a 401 for an outdated context`() =
        runTest {
            var userACalls = 0
            val engine =
                mockEngine { req ->
                    when {
                        req.bodyText.contains("user-b") -> respondJson(payload("for-b"))
                        userACalls++ == 0 -> respondJson(payload("for-a"))
                        else -> {
                            delay(100.milliseconds)
                            respondJson("{}", status = HttpStatusCode.Unauthorized)
                        }
                    }
                }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING + 1.milliseconds) // the poll for user-a is in flight
                provider.onContextSet(CTX_A, CTX_B)
                advanceTimeBy(POLLING * 2)

                assertTrue(engine.requestHistory.count { it.bodyText.contains("user-b") } > 1)
                assertEquals("for-b", provider.flag())
            }
        }

    @Test
    fun `should ignore a failure from an outdated context change`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        delay(100.milliseconds)
                        respondJson("{}", status = HttpStatusCode.InternalServerError)
                    } else {
                        respondJson(payload("for-a"))
                    }
                }
            withProvider(engine) { provider ->
                val outdated = async { runCatching { provider.onContextSet(CTX_A, CTX_B) } }
                runCurrent()
                provider.onContextSet(CTX_B, CTX_A)
                advanceTimeBy(1.minutes)

                assertTrue(outdated.await().isSuccess)
                assertEquals("for-a", provider.flag())
            }
        }

    @Test
    fun `should not serve the old context flags when a context change fails`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        respondJson("{}", status = HttpStatusCode.InternalServerError)
                    } else {
                        respondJson(payload("for-a"))
                    }
                }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_B) }

                assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
            }
        }

    @Test
    fun `should not serve the old context flags when a context change is rate limited`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        respondJson("{}", status = HttpStatusCode.TooManyRequests)
                    } else {
                        respondJson(payload("for-a"))
                    }
                }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_B) }

                assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
            }
        }

    @Test
    fun `should emit stale on a failed poll and ready once it recovers`() =
        runTest {
            var calls = 0
            val engine =
                mockEngine {
                    when (calls++) {
                        0 -> respondJson(payload("v1"), additionalHeaders = headersOf(HttpHeaders.ETag, "\"etag-a\""))
                        1 -> respondJson("{}", status = HttpStatusCode.InternalServerError)
                        else -> respondJson("", status = HttpStatusCode.NotModified)
                    }
                }
            withProvider(engine) { provider ->
                val events = mutableListOf<OpenFeatureProviderEvents>()
                backgroundScope.launch { provider.observe().toList(events) }
                runCurrent()
                advanceTimeBy(POLLING + 1.milliseconds)
                assertEquals("v1", provider.flag())
                advanceTimeBy(POLLING)

                assertEquals(
                    listOf(
                        OpenFeatureProviderEvents.ProviderReady::class,
                        OpenFeatureProviderEvents.ProviderStale::class,
                        OpenFeatureProviderEvents.ProviderReady::class,
                    ),
                    events.map { it::class },
                )
            }
        }

    @Test
    fun `should not poll when the polling interval is zero`() =
        runTest {
            val engine = mockEngine { respondJson(payload("v1")) }
            val provider =
                OfrepProvider(
                    OfrepOptions(
                        endpoint = FAKE_ENDPOINT,
                        httpClientEngine = engine,
                        pollingInterval = Duration.ZERO,
                        pollingDispatcher = StandardTestDispatcher(testScheduler),
                    ),
                )
            provider.initialize(CTX_A)
            advanceTimeBy(1.hours)
            provider.shutdown()

            assertEquals(1, engine.requestHistory.size)
        }

    @Test
    fun `should emit stale once when a poll is rate limited`() =
        runTest {
            var calls = 0
            val engine =
                mockEngine {
                    when (calls++) {
                        0 -> respondJson(payload("v1"))
                        1, 2 -> respondJson("{}", status = HttpStatusCode.TooManyRequests)
                        else -> respondJson(payload("v2"))
                    }
                }
            withProvider(engine) { provider ->
                val events = mutableListOf<OpenFeatureProviderEvents>()
                backgroundScope.launch { provider.observe().toList(events) }
                runCurrent()
                advanceTimeBy(POLLING * 2 + 1.milliseconds)
                assertEquals("v1", provider.flag())
                advanceTimeBy(POLLING)

                assertEquals("v2", provider.flag())
                assertEquals(
                    listOf(
                        OpenFeatureProviderEvents.ProviderReady::class,
                        OpenFeatureProviderEvents.ProviderStale::class,
                        OpenFeatureProviderEvents.ProviderReady::class,
                        OpenFeatureProviderEvents.ProviderConfigurationChanged::class,
                    ),
                    events.map { it::class },
                )
            }
        }

    @Test
    fun `should emit fatal and stop polling on 401 at init`() =
        runTest {
            val engine = mockEngine { respondJson("{}", status = HttpStatusCode.Unauthorized) }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING * 3)

                val event = provider.observe().first() as OpenFeatureProviderEvents.ProviderError
                assertEquals(ErrorCode.PROVIDER_FATAL, event.eventDetails?.errorCode)
                assertEquals(1, engine.requestHistory.size)
            }
        }

    @Test
    fun `should emit fatal and stop polling on 403 during a poll`() =
        runTest {
            var calls = 0
            val engine =
                mockEngine {
                    if (calls++ == 0) respondJson(payload("v1")) else respondJson("{}", status = HttpStatusCode.Forbidden)
                }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING * 3 + 1.milliseconds)

                val event = provider.observe().first() as OpenFeatureProviderEvents.ProviderError
                assertEquals(ErrorCode.PROVIDER_FATAL, event.eventDetails?.errorCode)
                assertEquals(2, engine.requestHistory.size)
            }
        }

    @Test
    fun `should emit configuration changed when polling updates the flags`() =
        runTest {
            var i = 0
            val engine = mockEngine { respondJson(payload(if (i++ == 0) "v1" else "v2")) }
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING + 1.milliseconds)
                assertEquals("v2", provider.flag())
                assertEquals(
                    listOf(OpenFeatureProviderEvents.ProviderConfigurationChanged(EventDetails(flagsChanged = setOf("flag")))),
                    events.toList(),
                )
            }
        }

    @Test
    fun `should emit ProviderReady when a poll succeeds after a failed poll`() =
        runTest {
            var i = 0
            val engine =
                mockEngine {
                    when (i++) {
                        1 -> respondJson("", HttpStatusCode.InternalServerError)
                        2 -> respondJson("", HttpStatusCode.NotModified)
                        else -> respondJson(payload("v$i"))
                    }
                }
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING + 1.milliseconds)
                assertTrue(events.last() is OpenFeatureProviderEvents.ProviderStale)
                advanceTimeBy(POLLING)
                assertTrue(
                    events.last() is OpenFeatureProviderEvents.ProviderReady,
                    "a 304 after a failure is a recovery",
                )
                advanceTimeBy(POLLING)
                assertTrue(events.last() is OpenFeatureProviderEvents.ProviderConfigurationChanged)
                assertEquals(3, events.size)
            }
        }

    @Test
    fun `should emit ProviderReady when a poll succeeds after a failed context change`() =
        runTest {
            var engineCallsForB = 0
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b") && engineCallsForB++ == 0) {
                        respondJson("", HttpStatusCode.InternalServerError)
                    } else {
                        respondJson(payload("v1"))
                    }
                }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_B) }
                val events = events(provider)
                advanceTimeBy(POLLING + 1.milliseconds)

                assertEquals("v1", provider.flag())
                assertEquals(
                    listOf(
                        OpenFeatureProviderEvents.ProviderReady(),
                        OpenFeatureProviderEvents.ProviderConfigurationChanged(EventDetails(flagsChanged = setOf("flag"))),
                    ),
                    events.toList(),
                )
            }
        }

    @Test
    fun `should not poll by default`() =
        runTest {
            val engine = mockEngine { respondJson(payload("v1")) }
            val provider =
                OfrepProvider(
                    OfrepOptions(
                        endpoint = FAKE_ENDPOINT,
                        httpClientEngine = engine,
                        pollingDispatcher = StandardTestDispatcher(testScheduler),
                    ),
                )
            provider.initialize(CTX_A)
            advanceTimeBy(1.hours)
            provider.shutdown()

            assertEquals(1, engine.requestHistory.size)
        }

    @Test
    fun `should run one polling loop after initializing twice`() =
        runTest {
            val engine = mockEngine { respondJson(payload("v1")) }
            withProvider(engine) { provider ->
                provider.initialize(CTX_A)
                advanceTimeBy(POLLING + 1.milliseconds)

                assertEquals(3, engine.requestHistory.size)
            }
        }

    @Test
    fun `should keep the cache when a 200 response has no flags`() =
        runTest {
            var i = 0
            val engine = mockEngine { respondJson(if (i++ == 0) payload("v1") else "{}") }
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING + 1.milliseconds)

                assertEquals("v1", provider.flag())
                assertEquals(listOf<OpenFeatureProviderEvents>(OpenFeatureProviderEvents.ProviderStale()), events.toList())
            }
        }

    @Test
    fun `should read an unknown flag error code as a general error`() =
        runTest {
            val engine =
                mockEngine {
                    respondJson("""{"flags":[{"key":"flag","value":"v1"},{"key":"broken","errorCode":"BRAND_NEW_CODE"}]}""")
                }
            withProvider(engine) { provider ->
                assertEquals("v1", provider.flag())
                assertFailsWith<OpenFeatureError.GeneralError> { provider.getStringEvaluation("broken", "d", null) }
            }
        }

    @Test
    fun `should keep serving flags as stale when a context change with the same cache key fails`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("pro")) {
                        respondJson("{}", status = HttpStatusCode.TooManyRequests)
                    } else {
                        respondJson(payload("for-a"))
                    }
                }
            withProvider(engine) { provider ->
                val events = events(provider)
                provider.onContextSet(CTX_A, CTX_A_PRO)
                runCurrent()

                assertEquals("for-a", provider.flag())
                assertTrue(events.last() is OpenFeatureProviderEvents.ProviderStale, "events: $events")
            }
        }

    @Test
    fun `should clear flags when a same targeting key context change fails with 401`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("pro")) {
                        respondJson("{}", status = HttpStatusCode.Unauthorized)
                    } else {
                        respondJson(payload("for-a"))
                    }
                }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_A_PRO) }

                assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
            }
        }

    @Test
    fun `should clear flags on a failed context change when a custom cache key includes the context`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("pro")) {
                        respondJson("{}", status = HttpStatusCode.InternalServerError)
                    } else {
                        respondJson(payload("for-a"))
                    }
                }
            val provider =
                OfrepProvider(
                    OfrepOptions(
                        endpoint = FAKE_ENDPOINT,
                        httpClientEngine = engine,
                        pollingDispatcher = StandardTestDispatcher(testScheduler),
                        cacheKeyGenerator = { it.asMap().toString() + it.getTargetingKey() },
                    ),
                )
            provider.initialize(CTX_A)
            assertFails { provider.onContextSet(CTX_A, CTX_A_PRO) }
            provider.shutdown()

            assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
        }

    @Test
    fun `should list added removed and changed flags in configuration changed`() =
        runTest {
            var i = 0
            val engine =
                mockEngine {
                    respondJson(
                        if (i++ == 0) {
                            """{"flags":[{"key":"same","value":"x"},{"key":"changed","value":"v1"},{"key":"removed","value":"r"}]}"""
                        } else {
                            """{"flags":[{"key":"same","value":"x"},{"key":"changed","value":"v2"},{"key":"added","value":"a"}]}"""
                        },
                    )
                }
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING + 1.milliseconds)

                val event = events.single() as OpenFeatureProviderEvents.ProviderConfigurationChanged
                assertEquals(setOf("changed", "removed", "added"), event.eventDetails?.flagsChanged)
            }
        }

    @Test
    fun `should resolve headers from the factory for every request`() =
        runTest {
            var token = 0
            val engine = mockEngine { respondJson(payload("v1")) }
            val provider =
                OfrepProvider(
                    OfrepOptions(
                        endpoint = FAKE_ENDPOINT,
                        httpClientEngine = engine,
                        pollingInterval = POLLING,
                        pollingDispatcher = StandardTestDispatcher(testScheduler),
                        headers = mapOf("Authorization" to "static"),
                        headersFactory = { mapOf("Authorization" to "Bearer t${token++}") },
                    ),
                )
            provider.initialize(CTX_A)
            advanceTimeBy(POLLING + 1.milliseconds)
            provider.shutdown()

            assertEquals(listOf("Bearer t0", "Bearer t1"), engine.requestHistory.map { it.headers[HttpHeaders.Authorization] })
        }

    @Test
    fun `should emit only ProviderReady on a successful context change`() =
        runTest {
            val engine = mockEngine { respondJson(payload("v1")) }
            withProvider(engine) { provider ->
                val events = events(provider)
                provider.onContextSet(CTX_A, CTX_B)
                runCurrent()

                assertEquals(listOf<OpenFeatureProviderEvents>(OpenFeatureProviderEvents.ProviderReady()), events.toList())
            }
        }

    @Test
    fun `should stop serving the old flags as soon as the cache key changes`() =
        runTest {
            val engine =
                mockEngine { req ->
                    val forB = req.bodyText.contains("user-b")
                    if (forB) delay(100.milliseconds)
                    respondJson(payload(if (forB) "for-b" else "for-a"))
                }
            withProvider(engine) { provider ->
                val contextChange = backgroundScope.launch { provider.onContextSet(CTX_A, CTX_B) }
                runCurrent()

                assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
                contextChange.join()
                assertEquals("for-b", provider.flag())
            }
        }

    @Test
    fun `should fail a same cache key context change when nothing is cached`() =
        runTest {
            val engine = mockEngine { respondJson("", HttpStatusCode.InternalServerError) }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_A_PRO) }

                assertFailsWith<OpenFeatureError.ProviderNotReadyError> { provider.flag() }
            }
        }

    @Test
    fun `should emit ProviderReady then ProviderConfigurationChanged when a poll recovers with new flags`() =
        runTest {
            var calls = 0
            val engine =
                mockEngine {
                    when (calls++) {
                        0 -> respondJson(payload("v1"))
                        1 -> respondJson("", HttpStatusCode.InternalServerError)
                        else -> respondJson(payload("v2"))
                    }
                }
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING * 2 + 1.milliseconds)

                assertEquals("v2", provider.flag())
                assertEquals(
                    listOf(
                        OpenFeatureProviderEvents.ProviderStale(),
                        OpenFeatureProviderEvents.ProviderReady(),
                        OpenFeatureProviderEvents.ProviderConfigurationChanged(EventDetails(flagsChanged = setOf("flag"))),
                    ),
                    events.toList(),
                )
            }
        }
}
