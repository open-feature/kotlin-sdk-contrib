package dev.openfeature.kotlin.contrib.providers.ofrep

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headers
import io.ktor.http.headersOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

internal const val FAKE_ENDPOINT = "http://localhost/"

internal fun mockEngineWithOneResponse(
    content: String = "",
    status: HttpStatusCode = HttpStatusCode.OK,
    additionalHeaders: Headers = headersOf(),
) = MockEngine {
    respond(
        content = content,
        status = status,
        headers =
            headers {
                appendAll(additionalHeaders)
                append(
                    HttpHeaders.ContentType,
                    ContentType.Application.Json.toString(),
                )
            },
    )
}

internal fun TestScope.mockEngineWithTwoResponses(
    firstContent: String,
    firstStatus: HttpStatusCode = HttpStatusCode.OK,
    firstAdditionalHeaders: Headers = headersOf(),
    secondContent: String,
    secondStatus: HttpStatusCode = HttpStatusCode.OK,
    secondAdditionalHeaders: Headers = headersOf(),
): MockEngine {
    var counter = 0
    return MockEngine.create {
        dispatcher = StandardTestDispatcher(testScheduler)
        addHandler {
            val (content, status, additionalHeaders) =
                when (counter++) {
                    0 -> arrayOf(firstContent, firstStatus, firstAdditionalHeaders)
                    1 -> arrayOf(secondContent, secondStatus, secondAdditionalHeaders)
                    else -> error("Only two calls expected")
                }
            respond(
                content = content as String,
                status = status as HttpStatusCode,
                headers =
                    headers {
                        appendAll(additionalHeaders as Headers)
                        append(
                            HttpHeaders.ContentType,
                            ContentType.Application.Json.toString(),
                        )
                    },
            )
        }
    } as MockEngine
}

internal fun TestScope.mockEngine(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): MockEngine =
    MockEngine(
        MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler(handler)
        },
    )

internal fun MockRequestHandleScope.respondJson(
    content: String,
    status: HttpStatusCode = HttpStatusCode.OK,
    additionalHeaders: Headers = headersOf(),
) = respond(
    content = content,
    status = status,
    headers =
        headers {
            appendAll(additionalHeaders)
            append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        },
)

internal val HttpRequestData.bodyText: String
    get() = (body as TextContent).text

/** each connection reads a [Channel] until it's closed; [failing] urls throw, [closing] urls end at once */
internal class FakeSse {
    val calls = mutableListOf<String>()
    val lastEventIds = mutableListOf<String?>()
    val failing = mutableSetOf<String>()
    val closing = mutableSetOf<String>()
    private val channels = mutableMapOf<String, Channel<Pair<String?, String>>>()

    val transport: SseTransport = { url, lastEventId, onOpen, onEvent ->
        calls += url
        lastEventIds += lastEventId
        if (url in failing) throw IllegalStateException("connection refused")
        val channel = Channel<Pair<String?, String>>(Channel.UNLIMITED).also { channels[url] = it }
        onOpen()
        if (url !in closing) {
            for ((id, data) in channel) onEvent(id, data)
        }
    }

    fun send(
        url: String,
        data: String,
        id: String? = null,
    ) {
        channels.getValue(url).trySend(id to data)
    }

    fun end(url: String) {
        channels.getValue(url).close()
    }
}
