package dev.openfeature.kotlin.contrib.providers.ofrep

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

// CREATED is the only background state; INITIALIZED means no activity has started yet
internal actual fun appActivity(): Flow<Boolean> =
    ProcessLifecycleOwner
        .get()
        .lifecycle.currentStateFlow
        .map { it != Lifecycle.State.CREATED }
