package dev.openfeature.kotlin.contrib.providers.ofrep.bean

import dev.openfeature.kotlin.sdk.EvaluationContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

data class OfrepOptions(
    /**
     * The endpoint of the OFREP API.
     *
     * Example: `https://mydomain.com/gofeatureflagproxy/`
     */
    val endpoint: String,
    /**
     * Timeout of the OFREP API calls.
     *
     * Default: `10.seconds`
     */
    val timeout: Duration = 10.seconds,
    /**
     * MaxIdleConnections is the maximum number of connexions in the connexion pool.
     *
     * Default: `1000`
     */
    val maxIdleConnections: Int = 1000,
    /**
     * The time to keep the connection open.
     *
     * Default: `2.hours`
     */
    val keepAliveDuration: Duration = 2.hours,
    /**
     * Headers to add to the OFREP calls
     * Default: empty
     */
    val headers: Map<String, String> = emptyMap(),
    /**
     * Polling interval to refresh the flags, `Duration.ZERO` disables polling ([OFREP ADR-0010](https://github.com/open-feature/protocol/blob/main/service/adrs/0010-disable-default-polling-for-static-context-providers.md))
     * Default: `Duration.ZERO`
     */
    val pollingInterval: Duration = Duration.ZERO,
    /**
     * Overrides the [HttpClientEngine] that is used to create the [HttpClient] for making HTTP
     * requests.
     */
    val httpClientEngine: HttpClientEngine? = null,
    /**
     * The [CoroutineDispatcher] to be used for polling the OFREP backend
     */
    val pollingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Key material identifying whose flags are cached ([OFREP ADR-0009](https://github.com/open-feature/protocol/blob/main/service/adrs/0009-local-storage-for-static-context-providers.md)).
     * When a context change fails, flags cached under the same key keep being served (stale), otherwise they're cleared (error).
     * Default: the targeting key
     */
    val cacheKeyGenerator: (EvaluationContext) -> String = { it.getTargetingKey() },
    /**
     * How flag changes are found after initialization, see [ChangeDetection]
     * Default: [ChangeDetection.SSE]
     */
    val changeDetection: ChangeDetection = ChangeDetection.SSE,
    /**
     * Headers resolved before each OFREP API call, e.g. a rotating token. Added after [headers], never sent to SSE urls.
     */
    val headersFactory: (suspend () -> Map<String, String>)? = null,
    /**
     * Turns the raw SSE `data` into an [OfrepSseEvent], for vendors that wrap the payload. Null skips the message.
     * Default: parses `data` as the OFREP event JSON
     */
    val sseEventParser: ((String) -> OfrepSseEvent?)? = null,
)
