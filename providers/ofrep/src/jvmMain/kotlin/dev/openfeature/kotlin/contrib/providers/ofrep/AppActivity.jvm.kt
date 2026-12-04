package dev.openfeature.kotlin.contrib.providers.ofrep

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal actual fun appActivity(): Flow<Boolean> = flowOf(true)
