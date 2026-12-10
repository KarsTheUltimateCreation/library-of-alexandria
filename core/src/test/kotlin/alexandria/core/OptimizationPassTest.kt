package alexandria.core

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
import alexandria.core.net.RateLimiter
import alexandria.core.net.RequestPriority
import alexandria.core.net.ServiceGate
import alexandria.core.ranking.ProviderHealth
import alexandria.core.refresh.FeedEntry
import alexandria.core.refresh.FeedPage
import alexandria.core.refresh.RefreshPolicy
import alexandria.core.refresh.RefreshPolicy.DAY
import alexandria.core.refresh.RefreshPolicy.HOUR
import alexandria.core.reliability.fakeImageClient
import alexandria.core.sources.SourceAdapter
import alexandria.core.sources.SourceRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pre-release optimization pass: refresh detection, request priority, memo-less hosts. */
class OptimizationPassTest {

    /** A provider whose chapters were released [gapMs] apart, the last [sinceLastMs] before "now". */
    private class Timed(
        override val id: String,
        private val clock: () -> Long,
        var count: Int,
        private val gapMs: Long,
        private val status: PublicationStatus = PublicationStatus.ONGOING,
        private val feed: (() -> FeedPage?)? = null,
    ) : SourceAdapter {
        val chapterCalls = AtomicInteger()
        var lastAt = 0L
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = emptyList<SourceSeries>()
        override suspend fun details(series: SourceSeries) = series.copy(title = "Example", authors = listOf("A"), status = status, detailed = true)
        override suspend fun chapters(series: SourceSeries, languages: List<String>): List<SourceChapter> {
            chapterCalls.incrementAndGet()
            return (1..count).map { n -> SourceChapter(id, series.id, "c$n", "Chapter $n", uploadedAt = lastAt - (count - n) * gapMs) }
        }
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) = emptyList<ReaderPage>()
        override fun seriesWebUrl(seriesId: String) = baseUrl
        override suspend fun updates(page: Int): FeedPage? = feed?.invoke()
    }

    private fun aggregator(store: InMemoryStore, now: () -> Long, vararg sources: SourceAdapter): Aggregator {
        val cache = CacheManager(store, clock = now)
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        return Aggregator(
            SourceRegistry(sources.toList(), ProviderHealth(store, now)), MetadataResolver(MangaBakaClient(client, json, "t"), AniListClient(client, json, "t"), cache),
            cache, fakeImageClient(), clock = now, detachedDispatcher = Dispatchers.Unconfined,
        )
    }

    private val s = AggregatorSettings(qualityOptimization = false)

    @Test
    fun `an explicit library update always asks the freshest provider`() = runTest {
        var now = 400 * DAY
        // Monthly series released a day ago: its adaptive interval is the 36 h maximum.
        val src = Timed("alpha", { now }, count = 12, gapMs = 30 * DAY).also { it.lastAt = now - DAY }
        val agg = aggregator(InMemoryStore(), { now }, src)
        val key = SeriesKey.Provider("alpha", "s1")
        val first = agg.update(key, null, true, true, s)
        val host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) }
        assertEquals(1, src.chapterCalls.get())
        assertTrue(RefreshPolicy.interval(first.state.cadenceMs, first.state.lastReleaseAt, PublicationStatus.ONGOING, now) >= 30 * HOUR)

        // A bonus chapter two hours later: well inside the adaptive interval, found all the same.
        now += 2 * HOUR
        src.count = 13
        src.lastAt = now - 10 * 60_000L
        val update = agg.update(key, first.state, false, true, s, hostChapters = host)
        assertEquals(2, src.chapterCalls.get(), "the primary list is asked on every explicit update")
        assertEquals(13, update.chapters!!.size)

        // Two updates in a row still share one fetch.
        now += 5 * 60_000L
        agg.update(key, update.state, false, true, s, hostChapters = update.chapters!!.map { HostChapter(it.url, it.name, it.releases) })
        assertEquals(2, src.chapterCalls.get())
    }

    @Test
    fun `a finished series' primary list is reused for at most a day's update cycle`() = runTest {
        var now = 400 * DAY
        val src = Timed("alpha", { now }, count = 40, gapMs = 7 * DAY, status = PublicationStatus.COMPLETED).also { it.lastAt = now - 300 * DAY }
        val agg = aggregator(InMemoryStore(), { now }, src)
        val key = SeriesKey.Provider("alpha", "s1")
        val first = agg.update(key, null, true, true, s)
        var host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) }
        var state = first.state

        now += 6 * HOUR
        state = agg.update(key, state, false, true, s, hostChapters = host).state
        assertEquals(1, src.chapterCalls.get(), "finished: reused within ${RefreshPolicy.FINISHED_PRIMARY_INTERVAL / HOUR} h")
        now += 15 * HOUR
        agg.update(key, state, false, true, s, hostChapters = host)
        assertEquals(2, src.chapterCalls.get(), "a daily update still asks")
    }

    @Test
    fun `a host without memos keeps incremental updates when the state is evicted`() = runTest {
        var now = 50 * DAY
        val src = Timed("alpha", { now }, count = 10, gapMs = 7 * DAY) { FeedPage(listOf(FeedEntry("other", now - 3 * DAY)), hasMore = true) }
            .also { it.lastAt = now - 2 * DAY }
        val store = InMemoryStore()
        val agg = aggregator(store, { now }, src)
        val key = SeriesKey.Provider("alpha", "s1")
        val first = agg.update(key, null, true, true, s)
        val host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) }
        // The host keeps no memo: chapters-only updates without the state, which the cache may have evicted.
        now += 20 * 60_000L
        agg.feeds.clear()
        agg.update(key, null, false, true, s, hostChapters = host)
        assertEquals(1, src.chapterCalls.get(), "the feed confirms the list unchanged")

        now += 2 * DAY
        agg.feeds.clear()
        agg.cache.remove("state:${key.value}")
        val quiet = agg.update(key, null, false, true, s, hostChapters = host)
        assertEquals(1, src.chapterCalls.get(), "state evicted: the recorded mark still lets the feed answer")
        assertNull(quiet.chapters, "the host keeps its list")

        // Without the record (as before this pass) the evicted state means a fetch.
        now += 2 * DAY
        agg.feeds.clear()
        agg.cache.remove("state:${key.value}")
        agg.cache.remove("mk:${key.value}")
        agg.update(key, null, false, true, s, hostChapters = host)
        assertEquals(2, src.chapterCalls.get())
    }

    @Test
    fun `reading takes rate-limit tokens before waiting bulk work`() = runTest {
        val limiter = RateLimiter(1, 1_000, key = "prio-test", clock = { testScheduler.currentTime })
        limiter.acquire() // the bucket is empty now
        val order = mutableListOf<String>()
        repeat(3) { i -> launch(RequestPriority.BULK) { limiter.acquire(); order += "bulk$i" } }
        runCurrent()
        delay(100)
        launch(RequestPriority.INTERACTIVE) { limiter.acquire(); order += "read" }
        testScheduler.advanceUntilIdle()
        assertEquals("read", order.first(), "order: $order")
        assertEquals(4, order.size)
    }

    @Test
    fun `bulk requests never hold every connection slot of a service`() = runTest {
        val service = "slot-test-${System.nanoTime()}"
        val held = AtomicInteger()
        val bulk = List(ServiceGate.MAX_CONCURRENT) { launch { ServiceGate.acquireSlot(service, RequestPriority.BULK.level); held.incrementAndGet() } }
        runCurrent()
        assertEquals(ServiceGate.MAX_CONCURRENT - 2, held.get(), "bulk keeps two slots free")
        var read = false
        launch { ServiceGate.acquireSlot(service, RequestPriority.INTERACTIVE.level); read = true }
        runCurrent()
        assertTrue(read, "a reading request gets a slot at once")
        bulk.forEach { it.cancel() }
        runCurrent()
        ServiceGate.releaseSlot(service, RequestPriority.INTERACTIVE.level)
        repeat(held.get()) { ServiceGate.releaseSlot(service, RequestPriority.BULK.level) }
    }

    @Test
    fun `library updates run as bulk work and reading as interactive`() = runTest {
        var now = 50 * DAY
        val seen = mutableListOf<String>()
        val src = object : SourceAdapter {
            override val id = "alpha"
            override val name = id
            override val baseUrl = "https://alpha.test"
            override val languages: Set<String>? = setOf("en")
            override suspend fun search(query: String) = emptyList<SourceSeries>()
            override suspend fun details(series: SourceSeries) = series.copy(title = "Example", detailed = true)
            override suspend fun chapters(series: SourceSeries, languages: List<String>): List<SourceChapter> {
                seen += "chapters:" + kotlin.coroutines.coroutineContext[RequestPriority]
                return listOf(SourceChapter(id, series.id, "c1", "Chapter 1"))
            }
            override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean): List<ReaderPage> {
                seen += "pages:" + kotlin.coroutines.coroutineContext[RequestPriority]
                return listOf(ReaderPage(0, "https://img.test/1.jpg"))
            }
            override fun seriesWebUrl(seriesId: String) = baseUrl
        }
        val agg = aggregator(InMemoryStore(), { now }, src)
        val key = SeriesKey.Provider("alpha", "s1")
        val first = agg.update(key, null, true, true, s)
        now += DAY
        agg.update(key, first.state, false, true, s, hostChapters = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) })
        agg.pages(first.chapters!!.first().url, first.chapters!!.first().releases, s)
        assertEquals(listOf("chapters:null", "chapters:BULK", "pages:INTERACTIVE"), seen)
    }
}
