package dev.openfeature.kotlin.contrib.providers.ofrep.bean

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.DefaultJson
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

internal expect fun defaultHttpEngine(options: OfrepOptions): HttpClientEngine

internal fun createHttpClient(options: OfrepOptions): HttpClient {
    val httpEngine = options.httpClientEngine ?: defaultHttpEngine(options)
    return HttpClient(httpEngine) {
        install(ContentNegotiation) {
            json(Json(DefaultJson) { ignoreUnknownKeys = true })
        }
        install(HttpTimeout)
        install(SSE)
    }
}
