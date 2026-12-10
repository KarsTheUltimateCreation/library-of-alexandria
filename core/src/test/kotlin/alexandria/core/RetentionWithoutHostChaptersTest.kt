package alexandria.core

import alexandria.core.cache.CacheManager
import alexandria.core.cache.InMemoryStore
import alexandria.core.config.AggregatorSettings
import alexandria.core.metadata.AniListClient
import alexandria.core.metadata.MangaBakaClient
import alexandria.core.metadata.MetadataResolver
import alexandria.core.model.ReaderPage
import alexandria.core.model.SourceChapter
import alexandria.core.model.SourceSeries
import alexandria.core.ranking.ProviderHealth
import alexandria.core.refresh.RefreshPolicy.DAY
import alexandria.core.reliability.fakeImageClient
import alexandria.core.sources.SourceAdapter
import alexandria.core.sources.SourceRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** Chapter retention for hosts that do not pass an entry's existing chapters back to `getMangaUpdate`. */
class RetentionWithoutHostChaptersTest {

    private class Src(override val id: String, var numbers: IntRange) : SourceAdapter {
        var down = false
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = emptyList<SourceSeries>()
        override suspend fun details(series: SourceSeries) = series.copy(title = "Example", authors = listOf("A"), year = 2020, detailed = true)
        override suspend fun chapters(series: SourceSeries, languages: List<String>): List<SourceChapter> {
            if (down) throw java.io.IOException("$id is down")
            return numbers.map { SourceChapter(id, series.id, "$id-$it", "Chapter $it") }
        }
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) = emptyList<ReaderPage>()
        override fun seriesWebUrl(seriesId: String) = baseUrl
    }

    private var now = 100 * DAY
    private val key = SeriesKey.Provider("alpha", "s1")

    private fun aggregator(vararg sources: SourceAdapter): Aggregator {
        val store = InMemoryStore()
        val cache = CacheManager(store, clock = { now })
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        return Aggregator(
            SourceRegistry(sources.toList(), ProviderHealth(store) { now }), MetadataResolver(MangaBakaClient(client, json, "t"), AniListClient(client, json, "t"), cache),
            cache, fakeImageClient(), clock = { now }, detachedDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun numbers(u: SeriesUpdate) = u.chapters.orEmpty().map { it.url.substringAfterLast(":").toDouble().toInt() }.toSet()

    /** A day later, with the failing provider's cached list gone (the list cache is bounded). */
    private fun later(agg: Aggregator, vararg sids: String) {
        now += DAY
        sids.forEach { agg.cache.remove("chl:$it:s1") }
    }

    @Test
    fun `chapters only a failing provider lists are served from the kept copy`() = runTest {
        val alpha = Src("alpha", 1..50)
        val beta = Src("beta", 1..55) // 51–55 only on beta
        val agg = aggregator(alpha, beta)
        val s = AggregatorSettings(qualityOptimization = false, manualLinks = mapOf(key.value to listOf("beta:s1")))
        val first = agg.update(key, null, true, true, s)
        assertEquals((1..55).toSet(), numbers(first))
        later(agg, "beta")
        beta.down = true
        val update = agg.update(key, first.state, false, true, s)
        assertEquals((1..55).toSet(), numbers(update), "beta's own chapters stay in the list")
    }

    @Test
    fun `a list that would lose chapters is withheld, within the retention window`() = runTest {
        val alpha = Src("alpha", 1..60) // single provider: every chapter is its own, too many to keep
        val agg = aggregator(alpha)
        val s = AggregatorSettings(qualityOptimization = false)
        val first = agg.update(key, null, true, true, s)
        later(agg, "alpha")
        alpha.down = true
        assertFailsWith<ChaptersWithheldException> { agg.update(key, first.state, false, true, s) }
        // Past the window the outage is accepted (a provider gone for good must not block the entry forever).
        now += 8 * DAY
        agg.cache.remove("chl:alpha:s1")
        assertNotNull(agg.update(key, first.state, false, true, s))
    }

    @Test
    fun `a host that passes its chapters keeps the usual retention and is never refused`() = runTest {
        val alpha = Src("alpha", 1..60)
        val agg = aggregator(alpha)
        val s = AggregatorSettings(qualityOptimization = false)
        val first = agg.update(key, null, true, true, s)
        val host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) }
        later(agg, "alpha")
        alpha.down = true
        val update = agg.update(key, first.state, false, true, s, hostChapters = host)
        // Rebuilt from the host's rows: unchanged, so no list is returned and the host keeps all 60.
        if (update.chapters != null) assertEquals((1..60).toSet(), numbers(update))
    }
}
