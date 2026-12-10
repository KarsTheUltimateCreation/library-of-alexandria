package alexandria.core.refresh

import alexandria.core.Aggregator
import alexandria.core.HostChapter
import alexandria.core.SeriesKey
import alexandria.core.cache.CacheManager
import alexandria.core.cache.InMemoryStore
import alexandria.core.config.AggregatorSettings
import alexandria.core.metadata.AniListClient
import alexandria.core.metadata.MangaBakaClient
import alexandria.core.metadata.MetadataResolver
import alexandria.core.model.PublicationStatus
import alexandria.core.model.ReaderPage
import alexandria.core.model.SourceChapter
import alexandria.core.model.SourceSeries
import alexandria.core.ranking.ProviderHealth
import alexandria.core.refresh.RefreshPolicy.DAY
import alexandria.core.refresh.RefreshPolicy.HOUR
import alexandria.core.reliability.fakeImageClient
import alexandria.core.sources.AdapterContext
import alexandria.core.sources.SourceAdapter
import alexandria.core.sources.SourceRegistry
import alexandria.core.sources.adapters.MangaPillAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RefreshPolicyTest {

    // ------------------------------------------------------------------ intervals

    @Test
    fun `intervals follow publication activity`() {
        val now = 1000 * DAY
        val week = 7 * DAY
        assertEquals(RefreshPolicy.MIN_INTERVAL, RefreshPolicy.interval(null, null, PublicationStatus.ONGOING, now), "no history: every update")
        assertEquals(RefreshPolicy.MIN_INTERVAL, RefreshPolicy.interval(week, now - 5 * DAY, PublicationStatus.ONGOING, now), "due: every update")
        assertEquals(RefreshPolicy.MIN_INTERVAL, RefreshPolicy.interval(week, now - 9 * DAY, PublicationStatus.ONGOING, now), "overdue: every update")
        val fresh = RefreshPolicy.interval(week, now - DAY, PublicationStatus.ONGOING, now)
        assertTrue(fresh in RefreshPolicy.MIN_INTERVAL..RefreshPolicy.MAX_ACTIVE_INTERVAL && fresh > RefreshPolicy.MIN_INTERVAL, "just released: less often ($fresh)")
        assertEquals(RefreshPolicy.MAX_ACTIVE_INTERVAL, RefreshPolicy.interval(30 * DAY, now - 2 * DAY, PublicationStatus.ONGOING, now), "monthly: capped")
        assertEquals(RefreshPolicy.MAX_ACTIVE_INTERVAL, RefreshPolicy.interval(week, now - 90 * DAY, PublicationStatus.ONGOING, now), "quiet")
        assertEquals(RefreshPolicy.DORMANT_INTERVAL, RefreshPolicy.interval(week, now - 200 * DAY, PublicationStatus.ONGOING, now), "dormant")
        assertEquals(RefreshPolicy.DORMANT_INTERVAL, RefreshPolicy.interval(week, now - DAY, PublicationStatus.COMPLETED, now), "finished")
        assertTrue(RefreshPolicy.MAX_ACTIVE_INTERVAL <= 36 * HOUR && RefreshPolicy.DORMANT_INTERVAL <= 72 * HOUR, "nothing is left unchecked for long")
    }

    // ------------------------------------------------------------------ shared feeds

    private class FeedSource(override val id: String, private val pages: List<FeedPage?>) : SourceAdapter {
        val requests = AtomicInteger()
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = emptyList<SourceSeries>()
        override suspend fun chapters(series: SourceSeries, languages: List<String>) = emptyList<SourceChapter>()
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) = emptyList<ReaderPage>()
        override fun seriesWebUrl(seriesId: String) = baseUrl
        override suspend fun updates(page: Int): FeedPage? {
            requests.incrementAndGet()
            return pages.getOrNull(page - 1)
        }
    }

    @Test
    fun `a feed says unchanged only when it reaches back past the last check`() = runTest {
        val now = 100 * DAY
        val page1 = FeedPage((0 until 10).map { FeedEntry("s$it", now - it * HOUR) }, hasMore = true) // back to now-9h
        val page2 = FeedPage((10 until 20).map { FeedEntry("s$it", now - it * HOUR) }, hasMore = true) // back to now-19h
        val src = FeedSource("p", listOf(page1, page2, null))
        val feeds = UpdateFeeds({ now }) { a, p -> a.updates(p) }

        assertEquals(true, feeds.changedSince(src, "s3", now - 6 * HOUR)?.first, "updated after the check")
        assertEquals(false, feeds.changedSince(src, "other", now - 6 * HOUR)?.first, "the page reaches back: unchanged")
        assertEquals(1, src.requests.get())
        // Last checked 15 h ago: the window grows by one page and is reused afterwards.
        assertEquals(true, feeds.changedSince(src, "s14", now - 15 * HOUR)?.first)
        assertEquals(false, feeds.changedSince(src, "other", now - 15 * HOUR)?.first)
        assertEquals(2, src.requests.get())
        // Last checked two days ago: page 3 fails, so nothing can be said (never a guess).
        assertNull(feeds.changedSince(src, "other", now - 2 * DAY))
        // Updates shortly before the check count as changed too (provider clocks and indexing lag).
        assertEquals(true, feeds.changedSince(src, "s7", now - 6 * HOUR)?.first)
    }

    @Test
    fun `a feed that ended or failed is handled conservatively`() = runTest {
        val now = 100 * DAY
        val ended = FeedSource("e", listOf(FeedPage(listOf(FeedEntry("a", now - HOUR)), hasMore = false)))
        val broken = FeedSource("b", emptyList())
        val feeds = UpdateFeeds({ now }) { a, p -> a.updates(p) }
        assertEquals(false, feeds.changedSince(ended, "x", now - 30 * DAY)?.first, "the whole feed was read")
        assertNull(feeds.changedSince(broken, "x", now - HOUR))
    }

    @Test
    fun `mangapill feed reads each card's series and time`() = runTest {
        val html = """
            <div class="grid grid-cols-2">
            <div><a href="/chapters/1-10403000/x-chapter-403"><div class="font-black">#403</div></a>
              <a href="/manga/5467/unordinary"><div class="font-bold">unOrdinary</div></a>
              <time-ago datetime="2026-12-10T02:30:26Z">x</time-ago></div>
            <div><a href="/chapters/2-1/y"><div class="font-black">#1</div></a>
              <a href="/manga/2741/iruma"><div class="font-bold">Iruma</div></a></div>
            </div>"""
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().body(html).build())
            server.start()
            val adapter = MangaPillAdapter(AdapterContext(OkHttpClient()), server.url("/").toString().trimEnd('/'))
            val page = assertNotNull(adapter.updates(1))
            assertEquals(listOf(FeedEntry("5467/unordinary", java.time.Instant.parse("2026-12-10T02:30:26Z").toEpochMilli())), page.entries, "a card without a time is skipped")
            assertTrue(page.hasMore, "the page never claims to be the whole history")
            assertNull(adapter.updates(2))
        }
    }

    // ------------------------------------------------------------------ the aggregator follows the feed

    private class Listed(override val id: String, var numbers: List<Int>, private val feed: () -> FeedPage?) : SourceAdapter {
        val chapterCalls = AtomicInteger()
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = emptyList<SourceSeries>()
        override suspend fun details(series: SourceSeries) = series.copy(title = "Example", detailed = true)
        override suspend fun chapters(series: SourceSeries, languages: List<String>): List<SourceChapter> {
            chapterCalls.incrementAndGet()
            return numbers.map { SourceChapter(id, series.id, "c$it", "Chapter $it") }
        }
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) = emptyList<ReaderPage>()
        override fun seriesWebUrl(seriesId: String) = baseUrl
        override suspend fun updates(page: Int) = feed()
    }

    @Test
    fun `library updates skip lists the feed confirms unchanged and fetch the ones it lists`() = runTest {
        var now = 50 * DAY
        var feedEntries = emptyList<FeedEntry>()
        val src = Listed("alpha", (1..10).toList()) { FeedPage(feedEntries + FeedEntry("other", now - 3 * DAY), hasMore = true) }
        val store = InMemoryStore()
        val cache = CacheManager(store, clock = { now })
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        val agg = Aggregator(
            SourceRegistry(listOf(src), ProviderHealth(store) { now }), MetadataResolver(MangaBakaClient(client, json, "t"), AniListClient(client, json, "t"), cache),
            cache, fakeImageClient(), clock = { now }, detachedDispatcher = Dispatchers.Unconfined,
        )
        val s = AggregatorSettings(qualityOptimization = false)
        val key = SeriesKey.Provider("alpha", "s1")
        val first = agg.update(key, null, true, true, s)
        val host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) }
        assertEquals(1, src.chapterCalls.get())

        now += 2 * DAY // well past any interval, but the feed covers it and does not list s1
        agg.feeds.clear()
        val quiet = agg.update(key, first.state, false, true, s, hostChapters = host)
        assertEquals(1, src.chapterCalls.get(), "confirmed unchanged by the feed")
        assertNull(quiet.chapters)

        now += 2 * DAY
        agg.feeds.clear()
        src.numbers = (1..11).toList()
        feedEntries = listOf(FeedEntry("s1", now - HOUR))
        val changed = agg.update(key, quiet.state, false, true, s, hostChapters = host)
        assertEquals(2, src.chapterCalls.get(), "listed by the feed: fetched")
        assertEquals(11, changed.chapters!!.size)
    }
}
