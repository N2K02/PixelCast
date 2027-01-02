package com.pixelcast.app

/** What part of the file one HTTP request gets. Never throws: TVs send some odd Range headers. */
internal sealed interface HttpRange {
    /** The whole file (no Range header, or one we can't read, which HTTP says to ignore). */
    data object Full : HttpRange
    data class Part(val start: Long, val end: Long) : HttpRange {
        val length: Long get() = end - start + 1
    }
    /** Asked for bytes the file doesn't have: answer 416. */
    data object Unsatisfiable : HttpRange

    companion object {
        private val SINGLE = Regex("^\\s*bytes\\s*=\\s*(\\d*)\\s*-\\s*(\\d*)\\s*$", RegexOption.IGNORE_CASE)

        /** [total] is the file size, which must be known and positive. */
        fun parse(header: String?, total: Long): HttpRange {
            if (total <= 0) return Unsatisfiable
            if (header == null) return Full
            val native = RustHttpRange.parse(header, total) ?: return parseKotlin(header, total)
            return when (native.status) {
                -1 -> Unsatisfiable
                0 -> Full
                else -> Part(native.start, native.end)
            }
        }

        internal fun parseKotlin(header: String?, total: Long): HttpRange {
            if (total <= 0) return Unsatisfiable
            val match = header?.let(SINGLE::matchEntire) ?: return Full
            val (first, last) = match.destructured
            if (first.isEmpty() && last.isEmpty()) return Full
            if (first.isEmpty()) {
                // "bytes=-500": the last 500 bytes. A number too big for a Long means "everything".
                val suffix = last.toLongOrNull() ?: Long.MAX_VALUE
                return if (suffix == 0L) Unsatisfiable else Part(maxOf(0L, total - suffix), total - 1)
            }
            val start = first.toLongOrNull() ?: return Unsatisfiable
            val end = if (last.isEmpty()) total - 1 else minOf(last.toLongOrNull() ?: Long.MAX_VALUE, total - 1)
            return if (start >= total || end < start) Unsatisfiable else Part(start, end)
        }
    }
}
