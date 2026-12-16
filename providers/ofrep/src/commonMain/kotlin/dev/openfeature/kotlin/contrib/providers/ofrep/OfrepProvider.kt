package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.ChangeDetection
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.FlagDto
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepProviderMetadata
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.RefetchMetadata
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.toEvaluationMetadata
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.toProviderEvaluation
import dev.openfeature.kotlin.contrib.providers.ofrep.controller.OfrepApi
import dev.openfeature.kotlin.contrib.providers.ofrep.enum.BulkEvaluationStatus
import dev.openfeature.kotlin.contrib.providers.ofrep.error.OfrepError
import dev.openfeature.kotlin.sdk.EvaluationContext
import dev.openfeature.kotlin.sdk.EvaluationMetadata
import dev.openfeature.kotlin.sdk.FeatureProvider
import dev.openfeature.kotlin.sdk.Hook
import dev.openfeature.kotlin.sdk.ImmutableContext
import dev.openfeature.kotlin.sdk.ProviderEvaluation
import dev.openfeature.kotlin.sdk.ProviderMetadata
import dev.openfeature.kotlin.sdk.Value
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents
import dev.openfeature.kotlin.sdk.events.OpenFeatureProviderEvents.EventDetails
import dev.openfeature.kotlin.sdk.exceptions.ErrorCode
import dev.openfeature.kotlin.sdk.exceptions.OpenFeatureError
import io.ktor.http.HttpHeaders
import io.ktor.http.fromHttpToGmtDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val SSE_DEBOUNCE = 50.milliseconds
private val DEFAULT_INACTIVITY_DELAY = 120.seconds

private class FlagCache(
    val flags: Map<String, FlagDto>,
    val metadata: EvaluationMetadata,
)

@OptIn(ExperimentalTime::class)
class OfrepProvider internal constructor(
    private val ofrepOptions: OfrepOptions,
    sseTransport: SseTransport?,
    private val appActivity: Flow<Boolean> = appActivity(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : FeatureProvider {
    constructor(ofrepOptions: OfrepOptions) : this(ofrepOptions, null)

    private val ofrepApi = OfrepApi(ofrepOptions)
    private val sseManager =
        SseManager(
            dispatcher = ofrepOptions.pollingDispatcher,
            baseUrl = ofrepApi.parsedEndpoint,
            transport = sseTransport ?: ofrepApi.httpClient.sseTransport(),
            parser = ofrepOptions.sseEventParser ?: ::defaultSseEventParser,
        )
    override val hooks: List<Hook<*>>
        get() = listOf()

    override val metadata: ProviderMetadata
        get() = OfrepProviderMetadata()

    @Volatile
    private var evaluationContext: EvaluationContext? = null

    // flags and flag set metadata are replaced together, so they always come from the same response
    @Volatile
    private var inMemoryCache: FlagCache? = null

    /** top-level `metadata` of the last accepted bulk response, EMPTY until then and after the cache is cleared */
    val flagSetMetadata: EvaluationMetadata
        get() = inMemoryCache?.metadata ?: EvaluationMetadata.EMPTY

    // keys added, removed or changed by the last accepted 200 response
    @Volatile
    private var flagsChanged: Set<String> = emptySet()

    // no request before this mark, for every trigger
    @Volatile
    private var retryAt: TimeMark? = null
    private var retryJob: Job? = null
    private val pollingScope: CoroutineScope = CoroutineScope(ofrepOptions.pollingDispatcher)
    private var pollingJob: Job? = null
    private var sseConsumerJob: Job? = null
    private var activityJob: Job? = null

    @Volatile
    private var paused = false

    // set by shutdown, so a context change still in flight can't write the cache or reconnect
    @Volatile
    private var closed = false

    @Volatile
    private var inactivityDelay = DEFAULT_INACTIVITY_DELAY

    private val statusFlow = MutableSharedFlow<OpenFeatureProviderEvents>(replay = 1)

    // ConfigurationChanged doesn't change the SDK status, so leaving Error/Stale needs Ready
    @Volatile
    private var degraded = false

    override fun observe(): Flow<OpenFeatureProviderEvents> = statusFlow

    private suspend fun emitEvent(event: OpenFeatureProviderEvents) {
        when (event) {
            is OpenFeatureProviderEvents.ProviderError, is OpenFeatureProviderEvents.ProviderStale -> degraded = true
            is OpenFeatureProviderEvents.ProviderReady -> degraded = false
            else -> {}
        }
        statusFlow.emit(event)
    }

    private fun OpenFeatureError.toProviderEvent(): OpenFeatureProviderEvents.ProviderError =
        OpenFeatureProviderEvents.ProviderError(
            eventDetails =
                EventDetails(
                    message = this.message,
                    errorCode = this.errorCode(),
                ),
        )

    private fun Throwable.toGeneralProviderEvent(): OpenFeatureProviderEvents.ProviderError =
        OpenFeatureProviderEvents.ProviderError(
            eventDetails =
                EventDetails(
                    message = this.message,
                    errorCode = ErrorCode.GENERAL,
                ),
        )

    private fun Throwable.isUnauthorized() = this is OfrepError.ApiUnauthorizedError || this is OfrepError.ForbiddenError

    override suspend fun initialize(initialContext: EvaluationContext?) {
        stopUpdates()
        closed = false
        this.evaluationContext = initialContext
        try {
            val bulkEvaluationStatus = evaluateFlags()
            if (bulkEvaluationStatus == BulkEvaluationStatus.RATE_LIMITED) {
                emitEvent(OpenFeatureError.GeneralError("Rate limited").toProviderEvent())
            } else {
                emitEvent(OpenFeatureProviderEvents.ProviderReady())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OpenFeatureError) {
            emitEvent(e.toProviderEvent())
        } catch (e: Exception) {
            if (e.isUnauthorized()) {
                emitEvent(OpenFeatureError.ProviderFatalError().toProviderEvent())
                return
            }
            emitEvent(e.toGeneralProviderEvent())
        }
        if (ofrepOptions.changeDetection == ChangeDetection.NONE) return
        if (ofrepOptions.pollingInterval.isPositive()) startPolling()
        startSseConsumer()
        startActivityWatcher()
    }

    /**
     * Start polling for flag updates
     */
    private fun startPolling() {
        pollingJob =
            pollingScope.launch {
                while (isActive) {
                    delay(ofrepOptions.pollingInterval)
                    if (!paused && !sseManager.isConnected) refresh()
                }
            }
    }

    private fun startSseConsumer() {
        sseConsumerJob =
            pollingScope.launch {
                for (meta in sseManager.refetches) {
                    // coalesce a burst of events into one request with the newest metadata
                    delay(SSE_DEBOUNCE)
                    refresh(sseManager.refetches.tryReceive().getOrNull() ?: meta)
                }
            }
    }

    // ADR-0010: refetch on return to the foreground unless a stream is still connected
    // ADR-0008: close the streams once the app has been inactive for the delay, then refetch without the etag
    private fun startActivityWatcher() {
        activityJob =
            pollingScope.launch {
                var backgrounded = false
                appActivity.distinctUntilChanged().collectLatest { active ->
                    if (!active) {
                        backgrounded = true
                        delay(inactivityDelay)
                        paused = true
                        sseManager.close()
                    } else if (backgrounded) {
                        backgrounded = false
                        if (paused) {
                            paused = false
                            ofrepApi.etag = null
                            refresh()
                        } else if (!sseManager.isConnected) {
                            refresh()
                        }
                    }
                }
            }
    }

    // refetch once the Retry-After window ends, so a change missed while rate limited isn't lost
    private fun scheduleRetry() {
        val wait = -(retryAt?.elapsedNow() ?: return)
        if (!wait.isPositive() || retryJob?.isActive == true) return
        retryJob =
            pollingScope.launch {
                delay(wait)
                retryJob = null
                refresh()
            }
    }

    private fun stopUpdates() {
        retryJob?.cancel()
        pollingJob?.cancel()
        sseConsumerJob?.cancel()
        activityJob?.cancel()
        paused = false
        sseManager.close()
    }

    // never throws, except on cancellation
    private suspend fun refresh(meta: RefetchMetadata? = null) {
        try {
            when (evaluateFlags(meta)) {
                BulkEvaluationStatus.RATE_LIMITED -> {
                    markStale()
                    scheduleRetry()
                }

                // onContextSet emits the events
                BulkEvaluationStatus.CONTEXT_CHANGED -> {}

                BulkEvaluationStatus.SUCCESS_NO_CHANGE ->
                    if (degraded) emitEvent(OpenFeatureProviderEvents.ProviderReady())

                BulkEvaluationStatus.SUCCESS_UPDATED -> {
                    if (degraded) emitEvent(OpenFeatureProviderEvents.ProviderReady())
                    emitEvent(OpenFeatureProviderEvents.ProviderConfigurationChanged(EventDetails(flagsChanged = flagsChanged)))
                }
            }
        } catch (e: CancellationException) {
            // rethrow only if we were cancelled, otherwise it's a failed request
            currentCoroutineContext().ensureActive()
            markStale()
        } catch (e: Exception) {
            if (e.isUnauthorized()) {
                emitEvent(OpenFeatureError.ProviderFatalError().toProviderEvent())
                stopUpdates()
                return
            }
            markStale()
        }
    }

    // keep serving the cache
    private suspend fun markStale() {
        if (!degraded) emitEvent(OpenFeatureProviderEvents.ProviderStale())
    }

    override fun getBooleanEvaluation(
        key: String,
        defaultValue: Boolean,
        context: EvaluationContext?,
    ): ProviderEvaluation<Boolean> = genericEvaluation(key, defaultValue)

    override fun getDoubleEvaluation(
        key: String,
        defaultValue: Double,
        context: EvaluationContext?,
    ): ProviderEvaluation<Double> = genericEvaluation(key, defaultValue)

    override fun getIntegerEvaluation(
        key: String,
        defaultValue: Int,
        context: EvaluationContext?,
    ): ProviderEvaluation<Int> = genericEvaluation(key, defaultValue)

    override fun getObjectEvaluation(
        key: String,
        defaultValue: Value,
        context: EvaluationContext?,
    ): ProviderEvaluation<Value> = genericEvaluation(key, defaultValue)

    override fun getStringEvaluation(
        key: String,
        defaultValue: String,
        context: EvaluationContext?,
    ): ProviderEvaluation<String> = genericEvaluation(key, defaultValue)

    override suspend fun onContextSet(
        oldContext: EvaluationContext?,
        newContext: EvaluationContext,
    ) {
        this.evaluationContext = newContext
        ofrepApi.etag = null
        val sameCacheKey =
            oldContext != null && ofrepOptions.cacheKeyGenerator(oldContext) == ofrepOptions.cacheKeyGenerator(newContext)
        if (!sameCacheKey) inMemoryCache = null

        val status =
            try {
                evaluateFlags()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return failContextChange(newContext, sameCacheKey, e)
            }
        when (status) {
            BulkEvaluationStatus.RATE_LIMITED -> {
                scheduleRetry()
                failContextChange(newContext, sameCacheKey, OpenFeatureError.GeneralError("Rate limited"))
            }
            BulkEvaluationStatus.CONTEXT_CHANGED -> Unit
            else -> emitEvent(OpenFeatureProviderEvents.ProviderReady())
        }
    }

    private fun failContextChange(
        context: EvaluationContext,
        sameCacheKey: Boolean,
        e: Exception,
    ) {
        degraded = true
        if (sameCacheKey && inMemoryCache != null && !e.isUnauthorized()) {
            // SDK 0.8.0 marks the provider ready once onContextSet returns, so report stale after that
            pollingScope.launch { if (!isOutdated(context)) statusFlow.emit(OpenFeatureProviderEvents.ProviderStale()) }
            return
        }
        // the SDK turns the exception into an error status
        inMemoryCache = null
        ofrepApi.etag = null
        throw e
    }

    override fun shutdown() {
        closed = true
        stopUpdates()
        ofrepApi.etag = null
    }

    private inline fun <reified T> genericEvaluation(
        key: String,
        defaultValue: T,
    ): ProviderEvaluation<T> {
        val cache = inMemoryCache?.flags ?: throw OpenFeatureError.ProviderNotReadyError()
        val flag = cache[key] ?: throw OpenFeatureError.FlagNotFoundError(key)

        if (flag.isError()) {
            when (flag.errorCode) {
                ErrorCode.FLAG_NOT_FOUND -> throw OpenFeatureError.FlagNotFoundError(key)
                ErrorCode.INVALID_CONTEXT -> throw OpenFeatureError.InvalidContextError()
                ErrorCode.PARSE_ERROR -> throw OpenFeatureError.ParseError(
                    flag.errorDetails ?: "parse error",
                )

                ErrorCode.PROVIDER_NOT_READY -> throw OpenFeatureError.ProviderNotReadyError()
                ErrorCode.TARGETING_KEY_MISSING -> throw OpenFeatureError.TargetingKeyMissingError()
                else -> throw OpenFeatureError.GeneralError(flag.errorDetails ?: "general error")
            }
        }
        return flag.toProviderEvaluation(defaultValue)
    }

    // results for a superseded context are reported as CONTEXT_CHANGED, so callers ignore them
    private suspend fun evaluateFlags(refetch: RefetchMetadata? = null): BulkEvaluationStatus {
        val requestContext = evaluationContext
        val status =
            try {
                requestFlags(requestContext, refetch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isOutdated(requestContext)) return BulkEvaluationStatus.CONTEXT_CHANGED
                throw e
            }
        return if (isOutdated(requestContext)) BulkEvaluationStatus.CONTEXT_CHANGED else status
    }

    private fun isOutdated(requestContext: EvaluationContext?) = closed || evaluationContext !== requestContext

    private suspend fun requestFlags(
        requestContext: EvaluationContext?,
        refetch: RefetchMetadata?,
    ): BulkEvaluationStatus {
        val context = requestContext ?: ImmutableContext()
        if (retryAt?.hasNotPassedNow() == true) return BulkEvaluationStatus.RATE_LIMITED

        try {
            val postBulkEvaluateFlags =
                this@OfrepProvider.ofrepApi.postBulkEvaluateFlags(context, refetch)
            val ofrepEvalResp = postBulkEvaluateFlags.apiResponse
            val httpResp = postBulkEvaluateFlags.httpResponse

            if (httpResp.status.value == 304) {
                return BulkEvaluationStatus.SUCCESS_NO_CHANGE
            }

            if (postBulkEvaluateFlags.isError()) {
                when (ofrepEvalResp?.errorCode) {
                    ErrorCode.PROVIDER_NOT_READY -> throw OpenFeatureError.ProviderNotReadyError()
                    ErrorCode.PARSE_ERROR -> throw OpenFeatureError.ParseError(
                        ofrepEvalResp.errorDetails ?: "",
                    )

                    ErrorCode.TARGETING_KEY_MISSING -> throw OpenFeatureError.TargetingKeyMissingError()
                    ErrorCode.INVALID_CONTEXT -> throw OpenFeatureError.InvalidContextError()
                    else -> throw OpenFeatureError.GeneralError(ofrepEvalResp?.errorDetails ?: "")
                }
            }
            if (isOutdated(requestContext)) {
                // context changed mid-request: the onContextSet for the new one applies its own response
                return BulkEvaluationStatus.CONTEXT_CHANGED
            }
            val flags = ofrepEvalResp?.flags ?: throw OpenFeatureError.GeneralError("No flags in OFREP bulk evaluation response")
            val inMemoryCacheNew = flags.associateBy { it.key }
            val old = inMemoryCache?.flags.orEmpty()
            flagsChanged = (old.keys + inMemoryCacheNew.keys).filterTo(mutableSetOf()) { old[it] != inMemoryCacheNew[it] }
            this.inMemoryCache = FlagCache(inMemoryCacheNew, (ofrepEvalResp?.metadata as? JsonObject).toEvaluationMetadata())
            ofrepApi.etag = httpResp.headers[HttpHeaders.ETag]
            val streams = ofrepEvalResp?.eventStreams.orEmpty()
            inactivityDelay = streams.mapNotNull { it.inactivityDelaySec }.minOrNull()?.seconds ?: DEFAULT_INACTIVITY_DELAY
            if (!paused && ofrepOptions.changeDetection == ChangeDetection.SSE) sseManager.connect(streams)
            return BulkEvaluationStatus.SUCCESS_UPDATED
        } catch (e: OfrepError.ApiTooManyRequestsError) {
            // a missing or invalid header keeps the current window
            retryDelay(e.response?.headers?.get(HttpHeaders.RetryAfter))?.let { retryAt = timeSource.markNow() + it }
            return BulkEvaluationStatus.RATE_LIMITED
        }
    }

    // seconds or an RFC 3339 date-time (OFREP OpenAPI), or an HTTP-date (RFC 9110)
    private fun retryDelay(retryAfter: String?): Duration? {
        val value = retryAfter?.trim() ?: return null
        value.toLongOrNull()?.let { return it.seconds }
        val date =
            runCatching { Instant.parse(value) }.getOrNull()
                ?: runCatching { Instant.fromEpochMilliseconds(value.fromHttpToGmtDate().timestamp) }.getOrNull()
        return date?.let { it - Clock.System.now() }
    }
}
