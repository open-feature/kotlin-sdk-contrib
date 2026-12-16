# Kotlin OFREP Provider

This provider is designed to use the [OpenFeature Remote Evaluation Protocol (OFREP)](https://openfeature.dev/specification/appendix-c).

## Supported platforms

| Supported | Platform             | Supported versions                                                             |
|-----------|----------------------|--------------------------------------------------------------------------------|
| ✅         | Android              |                                                                                |
| ✅         | JVM                  | JDK 11+                                                                        |
| ✅         | Native               | Linux x64                                                                      |
| ❌         | Native               | [Other native targets](https://kotlinlang.org/docs/native-target-support.html) |
| ✅         | Javascript (Node.js) |                                                                                |
| ✅         | Javascript (Browser) |                                                                                |
| ❌         | Wasm                 |                                                                                |


## Installation

<!-- x-release-please-start-version -->
```kotlin
implementation("dev.openfeature.kotlin.contrib.providers:ofrep:0.2.2")
```
<!-- x-release-please-end -->

## Usage

To use the `OfrepProvider` create an instance and use it as a provider:

```kotlin
val options = OfrepOptions(endpoint="https://localhost:8080")
val provider = OfrepProvider(options)
OpenFeatureAPI.setProviderAndWait(provider)
```

### Flag set metadata

The top-level `metadata` of the bulk evaluation response is available as `provider.flagSetMetadata`.
It is `EvaluationMetadata.EMPTY` until the first successful response, and it is cleared when a context change clears the cached flags.
Only string, number and boolean values are kept.

```kotlin
val version = provider.flagSetMetadata.getString("version")
```

## Real-time updates (SSE)

When the bulk evaluation response contains `eventStreams` ([OFREP ADR-0008](https://github.com/open-feature/protocol/blob/main/service/adrs/0008-sse-for-bulk-evaluation-changes.md)),
the provider connects to the advertised Server-Sent Events streams automatically, no configuration needed.
On a `refetchEvaluation` event it re-fetches the flags right away.

- Polling is off by default ([OFREP ADR-0010](https://github.com/open-feature/protocol/blob/main/service/adrs/0010-disable-default-polling-for-static-context-providers.md)). Set `pollingInterval` to opt in; polling is then skipped while all streams are connected, and resumes as soon as any stream drops. Dropped streams reconnect with exponential backoff.
- When the app returns to the foreground (Android process lifecycle, browser tab visibility), the provider refetches the flags unless a stream is still connected.
- After the app has been in the background for the server's `inactivityDelaySec`, or 120 seconds, the streams close and polling pauses. On return the provider refetches all flags without the ETag and reconnects.
- `OfrepOptions.headers` and `headersFactory` are only sent to the OFREP API, not to the SSE URLs: those URLs carry their own credentials. Reconnects send `Last-Event-ID`.
- `changeDetection` selects `SSE` (default), `POLLING` (ignore streams and poll) or `NONE` (no background refresh).
- `sseEventParser` maps the raw SSE `data` to an `OfrepSseEvent`, for vendors that wrap the payload.
- A flag update found by polling or SSE emits `ProviderConfigurationChanged` with the changed keys in `flagsChanged`. `ProviderReady` is emitted only on initialization, on context change, and on recovery after an error or stale state.

## Errors and rate limiting

- A failed refresh (network error, timeout, `5xx`, `429`) keeps the cached flags and emits `ProviderStale`; the next success emits `ProviderReady`.
- On `429`, no request is sent before `Retry-After` (seconds, an RFC 3339 date-time or an HTTP-date), and the flags are refetched once it passes.
- `401` and `403` emit a fatal error and stop all background updates.
- If a context change fails, flags cached under the same cache key (by default the same targeting key) keep being served as stale; otherwise they are cleared and the context change fails. Set `cacheKeyGenerator` to change the key.
- Requests time out after `timeout` (10 seconds by default).
