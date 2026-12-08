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
implementation("dev.openfeature.kotlin.contrib.providers:ofrep:0.1.0")
```
<!-- x-release-please-end -->

## Usage

To use the `OfrepProvider` create an instance and use it as a provider:

```kotlin
val options = OfrepOptions(endpoint="https://localhost:8080")
val provider = OfrepProvider(options)
OpenFeatureAPI.setProviderAndWait(provider)
```
