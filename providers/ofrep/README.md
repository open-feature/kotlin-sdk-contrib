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

```kotlin
implementation("dev.openfeature.kotlin.contrib.providers:ofrep:0.1.0")
```

## Usage

To use the `OfrepProvider` create an instance and use it as a provider:

```kotlin
val options = OfrepOptions(endpoint="https://localhost:8080")
val provider = OfrepProvider(options)
OpenFeatureAPI.setProviderAndWait(provider)
```

## Real-time updates (SSE)

When the bulk evaluation response contains `eventStreams` ([OFREP ADR-0008](https://github.com/open-feature/protocol/blob/main/service/adrs/0008-sse-for-bulk-evaluation-changes.md)),
the provider connects to the advertised Server-Sent Events streams automatically, no configuration needed.
On a `refetchEvaluation` event it re-fetches the flags right away.

- Polling is off by default ([OFREP ADR-0010](https://github.com/open-feature/protocol/blob/main/service/adrs/0010-disable-default-polling-for-static-context-providers.md)). Set `pollingInterval` to opt in; polling is then skipped while all streams are connected, and resumes as soon as any stream drops. Dropped streams reconnect with exponential backoff.
- When the app returns to the foreground (Android process lifecycle, browser tab visibility), the provider refetches the flags.
- After the app has been in the background for the server's `inactivityDelaySec`, or 120 seconds, the streams close and polling pauses. On return the provider refetches all flags without the ETag and reconnects.
- `OfrepOptions.headers` are only sent to the OFREP API, not to the SSE URLs: those URLs carry their own credentials.
- A flag update found by polling or SSE emits `ProviderConfigurationChanged`. `ProviderReady` is emitted only on initialization, on context change, and on recovery after an error.
