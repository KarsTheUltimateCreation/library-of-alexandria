package alexandria.core.fallback

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs

/**
 * Which page of another release replaces a failed page. Equal page counts do not prove equal page sequences (one
 * release adds a credits page at the start, another drops a blank one at the end), so the decision uses evidence
 * gathered around the failed page: up to [MAX_SHIFT] neighbours on each side are measured on the primary release
 * (pixel size and file size, read from the first bytes and the `Content-Range` of a ranged request) and compared with
 * the alternative's pages at each offset in `-MAX_SHIFT..MAX_SHIFT`.
 *
 * Per offset, a neighbour pair either **conflicts** (aspect ratios differ beyond [TOLERANCE], or the file sizes do not
 * scale together, see [BYTE_CONFLICT]) and rules the offset out, or supports it with one of these strengths, best first:
 *
 *  - [Evidence.IDENTICAL_FILES]: a neighbour is the same file on both (equal pixel size and equal byte length). Sites
 *    that re-host one scan serve identical files; two different pages practically never share both.
 *  - [Evidence.DISTINCT_SHAPES]: the neighbours' aspect ratios vary (a double spread, a cover, a credits page), and
 *    the alternative shows the same pattern at this offset.
 *  - [Evidence.BYTE_PROFILE]: page sizes vary across the neighbours (busy and quiet pages), and the alternative's file
 *    sizes follow them at this offset within [BYTE_AGREE] (re-encoding scales sizes roughly uniformly).
 *  - [Evidence.UNVERIFIED]: only uniform sizes were seen. They say nothing about order.
 *
 * Decision: the strongest offset is used when it is the only one at its strength (also when the page counts differ:
 * an extra credits page is skipped). Several offsets tied at the top: the same index when it is among them and the
 * counts match, else nothing. With nothing better than [Evidence.UNVERIFIED] (or nothing measurable), the same index is
 * used only when the counts match. That last case is not verified: a release with the same page count but a shifted
 * order could show a wrong page. It is reported as [Evidence.UNVERIFIED] so callers can say so.
 * No offset survives the comparison: no substitute (showing another page silently is worse than an error the user
 * can retry).
 */
object PageAlignment {
    data class Dims(val width: Int, val height: Int, val bytes: Long? = null) {
        val aspect: Double get() = height.toDouble() / width
    }

    enum class Evidence { IDENTICAL_FILES, DISTINCT_SHAPES, BYTE_PROFILE, UNVERIFIED }

    data class Decision(val target: Int, val evidence: Evidence)

    /** Neighbours measured on each side of the failed page, and offsets considered around its own index. */
    const val MAX_SHIFT = 2

    /** Relative aspect difference still counted as the same page (providers re-encode and crop slightly). */
    const val TOLERANCE = 0.03

    /** Neighbour aspect ratios this far apart (relative) make a shape pattern informative. */
    const val SHAPE_SPREAD = 0.08

    /** Largest/smallest primary file size at least this: the sizes say which pages are busy and which are quiet. */
    const val BYTE_SPREAD = 1.5

    /** Alternative/primary size ratios within this factor of each other: the sizes follow each other. */
    const val BYTE_AGREE = 1.35

    /** Ratios further apart than this factor: the files are not the same pages in the same order. */
    const val BYTE_CONFLICT = 2.0

    /** Size ratios needed (pairs with known sizes) before byte sizes count as evidence for or against an offset. */
    const val BYTE_PAIRS = 3

    /** The target page index on the alternative, or null when none can be justified; see [decide] for the evidence. */
    suspend fun map(
        index: Int,
        primarySize: Int,
        altSize: Int,
        primary: suspend (Int) -> Dims?,
        alt: suspend (Int) -> Dims?,
    ): Int? = decide(index, primarySize, altSize, primary, alt)?.target

    suspend fun decide(
        index: Int,
        primarySize: Int,
        altSize: Int,
        primary: suspend (Int) -> Dims?,
        alt: suspend (Int) -> Dims?,
    ): Decision? = coroutineScope {
        val sameCount = primarySize == altSize && index < altSize
        val neighbours = (-MAX_SHIFT..MAX_SHIFT).map { index + it }.filter { it != index && it in 0 until primarySize }
        // Probed together: these are small ranged requests to image hosts, and the reader is waiting.
        val measured = neighbours.map { n -> async { primary(n)?.takeIf { it.width > 0 && it.height > 0 }?.let { n to it } } }.awaitAll().filterNotNull()
        if (measured.isEmpty()) return@coroutineScope if (sameCount) Decision(index, Evidence.UNVERIFIED) else null
        val offsets = (-MAX_SHIFT..MAX_SHIFT).filter { index + it in 0 until altSize }
        val altIndices = offsets.flatMap { d -> measured.map { it.first + d } }.filter { it in 0 until altSize }.toSet()
        val altDims = altIndices.map { i -> async { i to alt(i)?.takeIf { it.width > 0 && it.height > 0 } } }.awaitAll().toMap()

        val aspects = measured.map { it.second.aspect }
        val shapesInformative = aspects.max() / aspects.min() >= 1 + SHAPE_SPREAD
        val sizes = measured.mapNotNull { it.second.bytes?.takeIf { b -> b > 0 } }
        val bytesInformative = sizes.size >= BYTE_PAIRS && sizes.max().toDouble() / sizes.min() >= BYTE_SPREAD

        val strength = HashMap<Int, Evidence>()
        for (d in offsets) {
            var compared = 0
            var conflict = false
            var identical = false
            val ratios = mutableListOf<Double>()
            for ((n, p) in measured) {
                val a = altDims[n + d] ?: continue
                compared++
                if (abs(a.aspect - p.aspect) > TOLERANCE * p.aspect) { conflict = true; break }
                val pb = p.bytes?.takeIf { it > 0 }
                val ab = a.bytes?.takeIf { it > 0 }
                if (pb != null && ab != null) {
                    ratios += ab.toDouble() / pb
                    if (pb == ab && p.width == a.width && p.height == a.height) identical = true
                }
            }
            if (conflict || compared == 0) continue
            val spread = if (ratios.size >= BYTE_PAIRS) ratios.max() / ratios.min() else null
            if (bytesInformative && spread != null && spread > BYTE_CONFLICT) continue
            strength[d] = when {
                identical -> Evidence.IDENTICAL_FILES
                shapesInformative -> Evidence.DISTINCT_SHAPES
                bytesInformative && spread != null && spread <= BYTE_AGREE -> Evidence.BYTE_PROFILE
                else -> Evidence.UNVERIFIED
            }
        }
        if (strength.isEmpty()) {
            // Nothing measurable on the alternative around the page: as good as no evidence. Otherwise every offset
            // conflicted: the releases do not list the same images there.
            val nothingMeasured = measured.all { (n, _) -> offsets.all { d -> altDims[n + d] == null } }
            return@coroutineScope if (sameCount && nothingMeasured) Decision(index, Evidence.UNVERIFIED) else null
        }
        val best = strength.values.min() // enum order: strongest first
        val top = strength.filterValues { it == best }.keys
        when {
            best == Evidence.UNVERIFIED -> if (sameCount && 0 in top) Decision(index, Evidence.UNVERIFIED) else null
            top.size == 1 -> Decision(index + top.single(), best)
            0 in top && sameCount -> Decision(index, best)
            else -> null
        }
    }
}
