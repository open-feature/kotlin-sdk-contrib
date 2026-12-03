@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents
import io.ktor.client.engine.mock.MockEngine
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private val POLLING = 10.minutes
private val CTX_A = ImmutableContext(targetingKey = "user-a")
private val CTX_B = ImmutableContext(targetingKey = "user-b")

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
                assertTrue(
                    engine.requestHistory
                        .last()
                        .bodyText
                        .contains("user-b"),
                )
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
                provider.onContextSet(CTX_A, CTX_B)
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
                advanceTimeBy(POLLING + 50.milliseconds) // the poll holds the lock
                val contextChange = launch { provider.onContextSet(CTX_A, CTX_B) }
                runCurrent()
                contextChange.cancel()
                advanceTimeBy(1.minutes)

                assertTrue(events.none { it is OpenFeatureProviderEvents.ProviderError }, "events: $events")
            }
        }
}
