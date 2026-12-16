@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.sdk.EvaluationMetadata
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.Value
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents
import io.ktor.client.engine.mock.MockEngine
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private val POLLING = 10.minutes
private const val SSE_URL = "https://sse.example.com/a"
private val CTX_A = ImmutableContext(targetingKey = "user-a")
private val CTX_B = ImmutableContext(targetingKey = "user-b")
private val CTX_A_PRO = ImmutableContext(targetingKey = "user-a", attributes = mapOf("plan" to Value.String("pro")))

private fun payload(
    version: String?,
    sseUrl: String? = null,
) = buildString {
    append("""{"flags":[{"key":"flag","value":"$version","reason":"STATIC"}]""")
    version?.let { append(""","metadata":{"version":"$it"}""") }
    sseUrl?.let { append(""","eventStreams":[{"type":"sse","url":"$it"}]""") }
    append("}")
}

private fun metadata(version: String) = EvaluationMetadata.builder().putString("version", version).build()

class OfrepProviderFlagSetMetadataTest {
    private val fake = FakeSse()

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
                fake.transport,
                flowOf(true),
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

    private fun TestScope.events(provider: OfrepProvider): List<OpenFeatureProviderEvents> {
        val events = mutableListOf<OpenFeatureProviderEvents>()
        backgroundScope.launch { provider.observe().collect { events += it } }
        runCurrent()
        events.clear() // drop the replayed event
        return events
    }

    @Test
    fun `should expose flag set metadata after initialize`() =
        runTest {
            withProvider(mockEngine { respondJson(payload("v1")) }) { provider ->
                assertEquals(metadata("v1"), provider.flagSetMetadata)
            }
        }

    @Test
    fun `should update flag set metadata after a polling refetch`() =
        runTest {
            var i = 0
            val engine = mockEngine { respondJson(payload(if (i++ == 0) "v1" else "v2")) }
            withProvider(engine) { provider ->
                val events = events(provider)
                advanceTimeBy(POLLING + 1.milliseconds)

                assertTrue(events.single() is OpenFeatureProviderEvents.ProviderConfigurationChanged)
                assertEquals(metadata("v2"), provider.flagSetMetadata)
            }
        }

    @Test
    fun `should update flag set metadata after an SSE refetch`() =
        runTest {
            var i = 0
            val engine = mockEngine { respondJson(payload(if (i++ == 0) "v1" else "v2", SSE_URL)) }
            withProvider(engine) { provider ->
                val events = events(provider)
                fake.send(SSE_URL, """{"type":"refetchEvaluation"}""")
                advanceTimeBy(100.milliseconds)

                assertTrue(events.single() is OpenFeatureProviderEvents.ProviderConfigurationChanged)
                assertEquals(metadata("v2"), provider.flagSetMetadata)
            }
        }

    @Test
    fun `should keep flag set metadata on a 304`() =
        runTest {
            var i = 0
            val engine =
                mockEngine {
                    if (i++ == 0) respondJson(payload("v1")) else respondJson("", HttpStatusCode.NotModified)
                }
            withProvider(engine) { provider ->
                advanceTimeBy(POLLING + 1.milliseconds)

                assertEquals(2, engine.requestHistory.size)
                assertEquals(metadata("v1"), provider.flagSetMetadata)
            }
        }

    @Test
    fun `should clear flag set metadata when a context change clears the cache`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("user-b")) {
                        respondJson("{}", HttpStatusCode.InternalServerError)
                    } else {
                        respondJson(payload("v1"))
                    }
                }
            withProvider(engine) { provider ->
                assertFails { provider.onContextSet(CTX_A, CTX_B) }

                assertEquals(EvaluationMetadata.EMPTY, provider.flagSetMetadata)
            }
        }

    @Test
    fun `should keep flag set metadata when a failed context change keeps the cache as stale`() =
        runTest {
            val engine =
                mockEngine { req ->
                    if (req.bodyText.contains("pro")) respondJson("{}", HttpStatusCode.TooManyRequests) else respondJson(payload("v1"))
                }
            withProvider(engine) { provider ->
                provider.onContextSet(CTX_A, CTX_A_PRO)

                assertEquals(metadata("v1"), provider.flagSetMetadata)
            }
        }

    @Test
    fun `should give empty flag set metadata when the response has none`() =
        runTest {
            var i = 0
            val engine =
                mockEngine {
                    if (i++ == 0) respondJson(payload(null)) else respondJson("""{"flags":[],"metadata":null}""")
                }
            withProvider(engine) { provider ->
                assertEquals(EvaluationMetadata.EMPTY, provider.flagSetMetadata)

                advanceTimeBy(POLLING + 1.milliseconds)
                assertEquals(EvaluationMetadata.EMPTY, provider.flagSetMetadata)
            }
        }

    @Test
    fun `should ignore flag set metadata values that are not strings numbers or booleans`() =
        runTest {
            val body =
                """
                {"flags":[{"key":"flag","value":"v","reason":"STATIC"}],
                 "metadata":{"version":"v1","count":3,"ratio":0.5,"live":true,"nested":{"a":1},"list":[1],"none":null}}
                """.trimIndent()
            withProvider(mockEngine { respondJson(body) }) { provider ->
                val expected =
                    EvaluationMetadata
                        .builder()
                        .putString("version", "v1")
                        .putInt("count", 3)
                        .putDouble("ratio", 0.5)
                        .putBoolean("live", true)
                        .build()
                assertEquals(expected, provider.flagSetMetadata)
            }
        }

    @Test
    fun `should ignore a flag set metadata that is not an object`() =
        runTest {
            val body = """{"flags":[{"key":"flag","value":"v","reason":"STATIC"}],"metadata":"v1"}"""
            withProvider(mockEngine { respondJson(body) }) { provider ->
                assertEquals(EvaluationMetadata.EMPTY, provider.flagSetMetadata)
                assertEquals("v", provider.getStringEvaluation("flag", "default", null).value)
            }
        }
}
