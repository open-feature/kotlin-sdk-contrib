package dev.openfeature.kotlin.contrib.providers.ofrep

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf

internal actual fun appActivity(): Flow<Boolean> {
    // undefined under node
    val document: dynamic = js("typeof document === 'undefined' ? null : document")
    if (document == null) return flowOf(true)
    return callbackFlow {
        val listener: (dynamic) -> Unit = { trySend(document.visibilityState != "hidden") }
        trySend(document.visibilityState != "hidden")
        document.addEventListener("visibilitychange", listener)
        awaitClose { document.removeEventListener("visibilitychange", listener) }
    }
}
