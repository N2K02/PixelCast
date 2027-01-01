package com.pixelcast.app

/** One thing to play. Uris are kept as text so the queue stays plain data. */
data class CastItem(
    val uri: String,
    val mime: String,
    val title: String,
    val subtitleUri: String? = null,
)

/** Where a seek may go: never before the start, and never so close to the end that the TV stops. */
internal object SeekLimits {
    private const val END_GAP_MS = 1_000L

    fun clamp(targetMs: Long, durationMs: Long): Long {
        CastNative.policy(1, targetMs, durationMs)?.let { return it }
        val latest = if (durationMs > 0) maxOf(0L, durationMs - END_GAP_MS) else Long.MAX_VALUE
        return targetMs.coerceIn(0L, latest)
    }
}

/** The files picked for this session and which one is playing. Immutable, so it is easy to test. */
data class CastQueue(val items: List<CastItem> = emptyList(), val index: Int = 0) {
    val current: CastItem? get() = items.getOrNull(index)
    val next: CastItem? get() = items.getOrNull(index + 1)
    val previous: CastItem? get() = items.getOrNull(index - 1)
    val hasNext: Boolean get() = next != null
    val hasPrevious: Boolean get() = previous != null

    fun skipTo(position: Int): CastQueue = if (position in items.indices) copy(index = position) else this

    /** Text for "2 of 5", or nothing when only one file was picked. */
    val label: String get() = if (items.size > 1) "${index + 1} of ${items.size}" else ""
}
