package alexandria.core.reliability

import alexandria.core.fallback.PageAlignment
import alexandria.core.fallback.PageAlignment.Dims
import alexandria.core.fallback.PageAlignment.Evidence
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which page of another release replaces a failed one, and on what evidence ([PageAlignment]). */
class PageAlignmentTest {

    private fun decide(index: Int, primary: List<Dims?>, alt: List<Dims?>) = runBlocking {
        PageAlignment.decide(index, primary.size, alt.size, { primary.getOrNull(it) }, { alt.getOrNull(it) })
    }

    /** A chapter of uniform portrait pages whose file sizes vary (busy and quiet pages). */
    private val sizes = listOf(410_000L, 180_000L, 520_000L, 260_000L, 610_000L, 150_000L, 380_000L, 440_000L, 230_000L, 500_000L)
    private fun page(bytes: Long?, w: Int = 1000, h: Int = 1500) = Dims(w, h, bytes)

    @Test
    fun `uniform sizes without file sizes keep the position only as unverified`() {
        val p = sizes.map { page(null) }
        val a = sizes.map { page(null, 800, 1200) }
        assertEquals(PageAlignment.Decision(5, Evidence.UNVERIFIED), decide(5, p, a))
        // Different counts and nothing to align by: no substitute.
        assertNull(decide(5, p, a + page(null, 800, 1200)))
    }

    @Test
    fun `file sizes reveal a shifted order at the same page count`() {
        // The alternative has a credits page first and lacks the last page: same count, every page one later.
        val p = sizes.map { page(it) }
        val a = listOf(page(90_000L, 800, 1200)) + sizes.dropLast(1).map { page(it * 7 / 10, 800, 1200) }
        val d = decide(5, p, a)
        assertEquals(PageAlignment.Decision(6, Evidence.BYTE_PROFILE), d)
    }

    @Test
    fun `file sizes that follow no offset rule out a substitute`() {
        val p = sizes.map { page(it) }
        val a = sizes.reversed().map { page(it, 800, 1200) }
        assertNull(decide(5, p, a))
    }

    @Test
    fun `identical files are the strongest evidence`() {
        val p = sizes.map { page(it) }
        val a = sizes.map { page(it) } // the same scan re-hosted
        assertEquals(PageAlignment.Decision(5, Evidence.IDENTICAL_FILES), decide(5, p, a))
    }

    @Test
    fun `distinct page shapes align releases with different counts`() {
        val p = listOf(page(null), page(null, 1600, 1200), page(null), page(null, 1000, 2500), page(null))
        val a = listOf(page(null, 1000, 1000)) + p // an extra credits page first
        assertEquals(PageAlignment.Decision(3, Evidence.DISTINCT_SHAPES), decide(2, p, a))
    }

    @Test
    fun `conflicting shapes at every offset give no substitute`() {
        val p = listOf(page(null), page(null, 1600, 1200), page(null), page(null, 1000, 2500), page(null))
        val a = List(5) { page(null, 1000, 1000) }
        assertNull(decide(2, p, a))
    }

    @Test
    fun `nothing measurable keeps the position only at the same count`() {
        val p = List(6) { null }
        assertEquals(PageAlignment.Decision(2, Evidence.UNVERIFIED), decide(2, p, List(6) { page(null) }))
        assertNull(decide(2, p, List(7) { page(null) }))
    }

    @Test
    fun `uniform file sizes are no evidence of order`() {
        // Sizes barely vary: a shifted release at the same count cannot be told apart (documented limitation).
        val p = List(10) { page(300_000L + it) }
        val a = List(10) { page(200_000L + it, 800, 1200) }
        assertEquals(Evidence.UNVERIFIED, decide(5, p, a)?.evidence)
    }
}
