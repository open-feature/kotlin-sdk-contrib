package dev.openfeature.kotlin.contrib.providers.ofrep.bean

/**
 * An OFREP SSE event ([OFREP ADR-0008](https://github.com/open-feature/protocol/blob/main/service/adrs/0008-sse-for-bulk-evaluation-changes.md)).
 * Only `refetchEvaluation` triggers a refetch; [etag] and [lastModified] are sent as `flagConfigEtag` and `flagConfigLastModified`.
 */
data class OfrepSseEvent(
    val type: String,
    val etag: String? = null,
    val lastModified: String? = null,
)
