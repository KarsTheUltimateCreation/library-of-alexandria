package alexandria.core.reconciliation

import alexandria.core.normalization.ChapterKind
import alexandria.core.normalization.ChapterNumber

/**
 * The chapter number hosts see (`SChapter.chapter_number`, a float they sort by, mark "read up to" with and send to
 * trackers). Identity never depends on it: chapter URLs carry the lossless key.
 *
 *  - Restarting seasons and per-volume numbering are made continuous ([CanonicalChapter.numberOffset]), so "S2 ·
 *    Chapter 3" follows season 1 instead of sharing chapter 3's number.
 *  - Fractions are decimals ("10.5" is 10.5) unless a chapter's parts collide or misorder as decimals: "10.1" and
 *    "10.10" are both 10.1, and "10.2" < "10.10" as parts but not as decimals. The parts of such a chapter are
 *    numbered by their part index instead (10.01 … 10.10), which keeps them distinct and in reading order, with the
 *    same whole number for trackers.
 */
object HostNumbers {
    fun of(chapters: List<CanonicalChapter>): List<Float> {
        val byWhole = chapters.mapNotNull { it.effectiveNumber }.filter { it.fraction != null }.groupBy { it.whole }
        val partIndexed = byWhole.filterValues { conflicting(it.mapNotNull { n -> n.fraction }.distinct()) }.keys
        return chapters.map { c ->
            val n = c.effectiveNumber ?: return@map -1f
            if (c.identity.kind == ChapterKind.UNKNOWN) return@map -1f
            val f = n.fraction
            if (f == null || n.whole !in partIndexed) n.toFloat() else (n.whole + partIndex(f) / scale(byWhole.getValue(n.whole))).toFloat()
        }
    }

    /** Fractions whose decimal values coincide or order differently from their part order. */
    private fun conflicting(fractions: List<String>): Boolean {
        if (fractions.size < 2) return false
        val decimals = fractions.map { ("0.$it").toDouble() }
        if (decimals.toSet().size < decimals.size) return true
        val byPart = fractions.sortedWith { a, b -> ChapterNumber(0, a).compareTo(ChapterNumber(0, b)) }
        return byPart.map { ("0.$it").toDouble() } != byPart.map { ("0.$it").toDouble() }.sorted()
    }

    private fun partIndex(f: String): Double = if (f.startsWith("0")) ("0.$f").toDouble() else f.trimStart('0').ifEmpty { "0" }.toDouble()

    private fun scale(numbers: List<ChapterNumber>): Double {
        val max = numbers.mapNotNull { it.fraction }.maxOf { partIndex(it) }
        return if (max < 100) 100.0 else 10_000.0
    }
}
