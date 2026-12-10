package alexandria.core.fallback

import kotlin.math.abs

/**
 * Which page of another release replaces a failed page. Equal page counts do not prove equal page sequences (one
 * release adds a credits page at the start, another drops a blank one at the end), so the decision uses evidence: the
 * dimensions of the failed page's neighbours on the primary release are compared with the alternative's pages around
 * the same position, and the offset at which they agree is used.
 *
 *  - Neighbours agree at exactly one offset: that offset (also when the counts differ, e.g. an extra credits page).
 *  - They agree at several offsets (uniform page sizes say nothing): the same index, and only when the counts match.
 *  - They agree at none: no substitute. Showing another page of the chapter silently is worse than an error the user
 *    can retry.
 *  - Nothing could be measured (primary unreachable, viewer pages): the same index when the counts match, as before.
 */
object PageAlignment {
    data class Dims(val width: Int, val height: Int) {
        val aspect: Double get() = height.toDouble() / width
    }

    /** Offsets considered around the failed page's own index. */
    const val MAX_SHIFT = 2

    /** Relative aspect difference still counted as the same page (providers re-encode and crop slightly). */
    const val TOLERANCE = 0.03

    suspend fun map(
        index: Int,
        primarySize: Int,
        altSize: Int,
        primary: suspend (Int) -> Dims?,
        alt: suspend (Int) -> Dims?,
    ): Int? {
        val sameCount = primarySize == altSize && index < altSize
        val neighbours = listOf(index - 1, index + 1).filter { it in 0 until primarySize }
        val measured = neighbours.mapNotNull { n -> primary(n)?.takeIf { it.width > 0 && it.height > 0 }?.let { n to it } }
        if (measured.isEmpty()) return if (sameCount) index else null
        val altCache = HashMap<Int, Dims?>()
        suspend fun altAt(i: Int): Dims? = if (i !in 0 until altSize) null else altCache.getOrPut(i) { alt(i)?.takeIf { it.width > 0 && it.height > 0 } }
        val agreeing = (-MAX_SHIFT..MAX_SHIFT).filter { d ->
            val target = index + d
            if (target !in 0 until altSize) return@filter false
            var compared = 0
            for ((n, dims) in measured) {
                val other = altAt(n + d) ?: continue
                compared++
                if (abs(other.aspect - dims.aspect) > TOLERANCE * dims.aspect) return@filter false
            }
            compared > 0
        }
        return when {
            agreeing.isEmpty() -> if (sameCount && measured.all { (n, _) -> altAt(n) == null }) index else null // nothing measurable on the alternative
            agreeing.size == 1 -> index + agreeing.single()
            0 in agreeing && sameCount -> index
            else -> null
        }
    }
}
