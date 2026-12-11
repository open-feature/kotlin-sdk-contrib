package dev.openfeature.kotlin.contrib.providers.ofrep

import dev.openfeature.kotlin.contrib.providers.ofrep.bean.EventStream
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.OfrepSseEvent
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.RefetchMetadata
import dev.openfeature.kotlin.contrib.providers.ofrep.bean.SseEvent
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.header
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.takeFrom
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val SSE_REFETCH_EVENT = "refetchEvaluation"
private val INITIAL_BACKOFF = 1.seconds
private val MAX_BACKOFF = 60.seconds
private val sseJson = Json { ignoreUnknownKeys = true }

/** returns when the stream ends, throws when the connection fails */
internal typealias SseTransport = suspend (
    url: String,
    lastEventId: String?,
    onOpen: () -> Unit,
    onEvent: (id: String?, data: String) -> Unit,
) -> Unit

// no OfrepOptions.headers: the SSE url is opaque and carries its own credentials
internal fun HttpClient.sseTransport(): SseTransport =
    { url, lastEventId, onOpen, onEvent ->
        sse(url, request = { lastEventId?.let { header("Last-Event-ID", it) } }) {
            onOpen()
            incoming.collect { event -> event.data?.let { onEvent(event.id, it) } }
        }
    }

internal fun defaultSseEventParser(data: String): OfrepSseEvent =
    sseJson.decodeFromString<SseEvent>(data).let { event ->
        OfrepSseEvent(event.type, event.etag, event.lastModified?.takeUnless { it is JsonNull }?.content)
    }

// never log the urls, they may carry tokens
internal class SseManager(
    dispatcher: CoroutineDispatcher,
    private val baseUrl: Url,
    private val transport: SseTransport,
    private val parser: (String) -> OfrepSseEvent? = ::defaultSseEventParser,
) {
    private class Connection {
        var job: Job? = null

        @Volatile
        var connected = false
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    @Volatile
    private var connections: Map<String, Connection> = emptyMap()

    val refetches = Channel<RefetchMetadata>(Channel.CONFLATED)

    val isConnected: Boolean
        get() = connections.let { c -> c.isNotEmpty() && c.values.all { it.connected } }

    fun connect(streams: List<EventStream>) {
        val urls = streams.filter { it.type == "sse" }.mapNotNull { resolveUrl(it) }.toSet()
        val current = connections
        if (urls == current.keys && current.values.all { it.job?.isActive == true }) return

        current.values.forEach { it.job?.cancel() }
        connections =
            urls.associateWith { url ->
                Connection().also { conn -> conn.job = scope.launch { runConnection(url, conn) } }
            }
    }

    fun close() {
        connections = emptyMap()
        // not scope.cancel(): the manager can connect again after a re-initialize
        scope.coroutineContext.cancelChildren()
        while (refetches.tryReceive().isSuccess) {
            // drop pending refetches
        }
    }

    private fun resolveUrl(stream: EventStream): String? {
        stream.url?.let { return it }
        val endpoint = stream.endpoint ?: return null
        return try {
            val origin =
                endpoint.origin?.let { URLBuilder(it) }
                    ?: URLBuilder(protocol = baseUrl.protocol, host = baseUrl.host, port = baseUrl.specifiedPort)
            origin.takeFrom(endpoint.requestUri).buildString()
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun CoroutineScope.runConnection(
        url: String,
        conn: Connection,
    ) {
        var backoff: Duration = INITIAL_BACKOFF
        var firstAttempt = true
        var lastEventId: String? = null
        while (isActive) {
            val reconnect = !firstAttempt
            firstAttempt = false
            try {
                transport(
                    url,
                    lastEventId,
                    {
                        conn.connected = true
                        // pick up changes missed while disconnected
                        if (reconnect) refetches.trySend(RefetchMetadata(null, null))
                    },
                    { id, data ->
                        id?.let { lastEventId = it }
                        // reset only once a message arrives, so accept-then-close servers can't cause refetch storms
                        backoff = INITIAL_BACKOFF
                        onData(data)
                    },
                )
            } catch (e: Exception) {
                // rethrows only our own cancellation; not logged, the message may contain the url
                ensureActive()
            }
            conn.connected = false
            delay(backoff)
            backoff = minOf(backoff * 2, MAX_BACKOFF)
        }
    }

    private fun onData(data: String) {
        val event =
            try {
                parser(data)
            } catch (e: Exception) {
                null
            } ?: return
        if (event.type != SSE_REFETCH_EVENT) return
        refetches.trySend(RefetchMetadata(event.etag, event.lastModified))
    }
}
