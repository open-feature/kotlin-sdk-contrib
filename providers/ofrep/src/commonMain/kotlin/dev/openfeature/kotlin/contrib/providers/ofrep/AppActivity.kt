package dev.openfeature.kotlin.contrib.providers.ofrep

import kotlinx.coroutines.flow.Flow

/** emits true while the app is in the foreground */
internal expect fun appActivity(): Flow<Boolean>
