package dev.openfeature.kotlin.contrib.providers.ofrep.bean

/**
 * How the provider finds flag changes after initialization ([OFREP ADR-0008](https://github.com/open-feature/protocol/blob/main/service/adrs/0008-sse-for-bulk-evaluation-changes.md)).
 */
enum class ChangeDetection {
    /** connects to the SSE streams the server advertises, and polls only if `pollingInterval` is set */
    SSE,

    /** ignores SSE streams and polls at `pollingInterval` */
    POLLING,

    /** no background refresh: flags change only on initialization and context change */
    NONE,
}
