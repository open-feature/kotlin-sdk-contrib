package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.FlagDto
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepOptions
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepProviderMetadata
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.toProviderEvaluation
import dev.openfeature.kotlin.contrib.providers.ofrep.controller.OfrepApi
import dev.openfeature.kotlin.contrib.providers.ofrep.enum.BulkEvaluationStatus
import dev.openfeature.kotlin.contrib.providers.ofrep.error.OfrepError
import dev.openfeature.kotlin.sdk.EvaluationContext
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class OfrepProvider(
    private val ofrepOptions: OfrepOptions,
) : FeatureProvider {
    private val ofrepApi = OfrepApi(ofrepOptions)
    override val hooks: List<Hook<*>>
        get() = listOf()

    override val metadata: ProviderMetadata
        get() = OfrepProviderMetadata()

    @Volatile
    private var evaluationContext: EvaluationContext? = null

    @Volatile
    private var inMemoryCache: Map<String, FlagDto>? = null

    @Volatile
    private var retryAfter: Instant? = null
    private val pollingScope: CoroutineScope = CoroutineScope(ofrepOptions.pollingDispatcher)
    private var pollingJob: Job? = null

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
        if (ofrepOptions.pollingInterval.isPositive()) startPolling()
    }

    /**
     * Start polling for flag updates
     */
    private fun startPolling() {
        pollingJob =
            pollingScope.launch {
                while (isActive) {
                    delay(ofrepOptions.pollingInterval)
                    refresh()
                }
            }
    }

    // never throws, except on cancellation
    private suspend fun refresh() {
        try {
            when (evaluateFlags()) {
                BulkEvaluationStatus.RATE_LIMITED -> markStale()

                // onContextSet emits the events
                BulkEvaluationStatus.CONTEXT_CHANGED -> {}

                BulkEvaluationStatus.SUCCESS_NO_CHANGE ->
                    if (degraded) emitEvent(OpenFeatureProviderEvents.ProviderReady())

                BulkEvaluationStatus.SUCCESS_UPDATED ->
                    emitEvent(
                        if (degraded) {
                            OpenFeatureProviderEvents.ProviderReady()
                        } else {
                            OpenFeatureProviderEvents.ProviderConfigurationChanged()
                        },
                    )
            }
        } catch (e: CancellationException) {
            // rethrow only if we were cancelled, otherwise it's a failed request
            currentCoroutineContext().ensureActive()
            markStale()
        } catch (e: Exception) {
            if (e.isUnauthorized()) {
                emitEvent(OpenFeatureError.ProviderFatalError().toProviderEvent())
                pollingJob?.cancel()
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
        emitEvent(OpenFeatureProviderEvents.ProviderStale())

        val status =
            try {
                evaluateFlags()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failContextChange(e)
            }
        when (status) {
            BulkEvaluationStatus.RATE_LIMITED -> failContextChange(OpenFeatureError.GeneralError("Rate limited"))
            BulkEvaluationStatus.CONTEXT_CHANGED -> Unit
            else -> emitEvent(OpenFeatureProviderEvents.ProviderReady())
        }
    }

    // the SDK turns the exception into an error status; never serve the previous context's flags
    private fun failContextChange(e: Exception): Nothing {
        inMemoryCache = null
        ofrepApi.etag = null
        degraded = true
        throw e
    }

    override fun shutdown() {
        pollingJob?.cancel()
        ofrepApi.etag = null
    }

    private inline fun <reified T> genericEvaluation(
        key: String,
        defaultValue: T,
    ): ProviderEvaluation<T> {
        val cache = inMemoryCache ?: throw OpenFeatureError.ProviderNotReadyError()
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
    private suspend fun evaluateFlags(): BulkEvaluationStatus {
        val requestContext = evaluationContext
        val status =
            try {
                requestFlags(requestContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (evaluationContext !== requestContext) return BulkEvaluationStatus.CONTEXT_CHANGED
                throw e
            }
        return if (evaluationContext !== requestContext) BulkEvaluationStatus.CONTEXT_CHANGED else status
    }

    private suspend fun requestFlags(requestContext: EvaluationContext?): BulkEvaluationStatus {
        val context = requestContext ?: ImmutableContext()
        if (this.retryAfter != null && this.retryAfter!! > Clock.System.now()) {
            return BulkEvaluationStatus.RATE_LIMITED
        }

        try {
            val postBulkEvaluateFlags =
                this@OfrepProvider.ofrepApi.postBulkEvaluateFlags(context)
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
            if (evaluationContext !== requestContext) {
                // context changed mid-request: the onContextSet for the new one applies its own response
                return BulkEvaluationStatus.CONTEXT_CHANGED
            }
            val inMemoryCacheNew = ofrepEvalResp?.flags?.associateBy { it.key } ?: emptyMap()
            this.inMemoryCache = inMemoryCacheNew
            ofrepApi.etag = httpResp.headers[HttpHeaders.ETag]
            return BulkEvaluationStatus.SUCCESS_UPDATED
        } catch (e: OfrepError.ApiTooManyRequestsError) {
            this.retryAfter = calculateRetryDate(e.response?.headers?.get("Retry-After") ?: "")
            return BulkEvaluationStatus.RATE_LIMITED
        }
    }

    // seconds or an RFC 3339 date-time, per the OFREP OpenAPI spec
    private fun calculateRetryDate(retryAfter: String): Instant? =
        retryAfter.toIntOrNull()?.let { Clock.System.now() + it.seconds }
            ?: runCatching { Instant.parse(retryAfter) }.getOrNull()
}
