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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    // one bulk evaluation at a time, so an old context's response can't land after a newer one
    private val mutex = Mutex()
    override val hooks: List<Hook<*>>
        get() = listOf()

    override val metadata: ProviderMetadata
        get() = OfrepProviderMetadata()

    @Volatile
    private var evaluationContext: EvaluationContext? = null

    @Volatile
    private var inMemoryCache: Map<String, FlagDto> = emptyMap()
    private var retryAfter: Instant? = null
    private val pollingScope: CoroutineScope = CoroutineScope(ofrepOptions.pollingDispatcher)
    private var pollingJob: Job? = null

    private val statusFlow = MutableSharedFlow<OpenFeatureProviderEvents>(replay = 1)

    override fun observe(): Flow<OpenFeatureProviderEvents> = statusFlow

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

    override suspend fun initialize(initialContext: EvaluationContext?) {
        this.evaluationContext = initialContext
        try {
            val bulkEvaluationStatus = evaluateFlags()
            if (bulkEvaluationStatus == BulkEvaluationStatus.RATE_LIMITED) {
                statusFlow.emit(OpenFeatureError.GeneralError("Rate limited").toProviderEvent())
            } else {
                statusFlow.emit(OpenFeatureProviderEvents.ProviderReady())
            }
        } catch (e: CancellationException) {
            statusFlow.emit(e.toGeneralProviderEvent())
            // If the coroutine was canceled, let's propagate the CancellationException
            throw e
        } catch (e: OpenFeatureError) {
            statusFlow.emit(e.toProviderEvent())
        } catch (e: Exception) {
            statusFlow.emit(e.toGeneralProviderEvent())
        }
        startPolling()
    }

    /**
     * Start polling for flag updates
     */
    private fun startPolling() {
        pollingJob =
            pollingScope.launch {
                while (isActive) {
                    try {
                        delay(ofrepOptions.pollingInterval)
                        val resp = evaluateFlags()

                        when (resp) {
                            BulkEvaluationStatus.RATE_LIMITED,
                            BulkEvaluationStatus.SUCCESS_NO_CHANGE,
                            BulkEvaluationStatus.CONTEXT_CHANGED,
                            -> {
                                // Nothing to do !
                                //
                                // if rate limited: the provider should already be in stale status and
                                //    we don't need to emit an event or call again the API
                                //
                                // if no change: the provider should already be in ready status and
                                //    we don't need to emit an event if nothing has changed
                                //
                                // if the context changed: onContextSet emits the events
                            }

                            BulkEvaluationStatus.SUCCESS_UPDATED -> {
                                // TODO: we should migrate to configuration change event when it's available
                                // in the kotlin SDK
                                statusFlow.emit(OpenFeatureProviderEvents.ProviderReady())
                            }
                        }
                    } catch (e: CancellationException) {
                        // expected to happen when the provider is shut down, no need to emit an error event. The while
                        // loop will terminate gracefully.
                    } catch (e: OfrepError.ApiTooManyRequestsError) {
                        // in that case the provider is just stale because we were not able to
                        statusFlow.emit(OpenFeatureProviderEvents.ProviderStale())
                    } catch (e: Throwable) {
                        statusFlow.emit(e.toGeneralProviderEvent())
                    }
                }
            }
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
        this.statusFlow.emit(OpenFeatureProviderEvents.ProviderStale())

        try {
            // the etag belongs to the previous context, a 304 would keep its flags
            val postBulkEvaluateFlags = evaluateFlags(useEtag = false)
            // we don't emit event if the evaluation is rate limited because
            // the provider is still stale
            if (postBulkEvaluateFlags != BulkEvaluationStatus.RATE_LIMITED) {
                statusFlow.emit(OpenFeatureProviderEvents.ProviderReady())
            }
        } catch (e: CancellationException) {
            // If the coroutine was canceled, let's propagate the CancellationException
            statusFlow.emit(e.toGeneralProviderEvent())
            throw e
        } catch (e: OpenFeatureError) {
            statusFlow.emit(e.toProviderEvent())
        } catch (e: Exception) {
            statusFlow.emit(e.toGeneralProviderEvent())
        }
    }

    override fun shutdown() {
        pollingJob?.cancel()
    }

    private inline fun <reified T> genericEvaluation(
        key: String,
        defaultValue: T,
    ): ProviderEvaluation<T> {
        val flag = this.inMemoryCache[key] ?: throw OpenFeatureError.FlagNotFoundError(key)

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

    // context read inside the lock, so a queued call uses the latest one
    private suspend fun evaluateFlags(useEtag: Boolean = true): BulkEvaluationStatus =
        mutex.withLock { evaluateFlagsLocked(evaluationContext, useEtag) }

    private suspend fun evaluateFlagsLocked(
        requestContext: EvaluationContext?,
        useEtag: Boolean,
    ): BulkEvaluationStatus {
        val context = requestContext ?: ImmutableContext()
        if (this.retryAfter != null && this.retryAfter!! > Clock.System.now()) {
            return BulkEvaluationStatus.RATE_LIMITED
        }

        try {
            val postBulkEvaluateFlags =
                this@OfrepProvider.ofrepApi.postBulkEvaluateFlags(context, useEtag)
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
                // context changed mid-request: onContextSet is queued and fetches the new one
                return BulkEvaluationStatus.CONTEXT_CHANGED
            }
            val inMemoryCacheNew = ofrepEvalResp?.flags?.associateBy { it.key } ?: emptyMap()
            this.inMemoryCache = inMemoryCacheNew
            return BulkEvaluationStatus.SUCCESS_UPDATED
        } catch (e: OfrepError.ApiTooManyRequestsError) {
            this.retryAfter = calculateRetryDate(e.response?.headers?.get("Retry-After") ?: "")
            return BulkEvaluationStatus.RATE_LIMITED
        }
    }

    private fun calculateRetryDate(retryAfter: String): Instant? {
        if (retryAfter.isEmpty()) {
            return null
        }

        return try {
            // If retryAfter is a number, it represents seconds to wait.
            val delayInSeconds = retryAfter.toInt().seconds
            Clock.System.now() + delayInSeconds
        } catch (e: NumberFormatException) {
            // If retryAfter is not a number, it's an HTTP-date.
            Instant.parse(retryAfter)
        }
    }
}
