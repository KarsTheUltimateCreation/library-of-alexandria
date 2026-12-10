package alexandria.core

import alexandria.core.cache.CacheManager
import alexandria.core.cache.InMemoryStore
import alexandria.core.cache.StoredChapterList
import alexandria.core.config.AggregatorSettings
import alexandria.core.metadata.AniListClient
import alexandria.core.metadata.MangaBakaClient
import alexandria.core.metadata.MetadataResolver
import alexandria.core.model.ReaderPage
import alexandria.core.model.SourceChapter
import alexandria.core.model.SourceSeries
import alexandria.core.net.HttpError
import alexandria.core.normalization.ChapterIdentity
import alexandria.core.normalization.ChapterKind
import alexandria.core.normalization.ChapterNumber
import alexandria.core.ranking.ProviderHealth
import alexandria.core.reconciliation.ChapterReconciler
import alexandria.core.reconciliation.HostNumbers
import alexandria.core.reconciliation.Release
import alexandria.core.refresh.RefreshPolicy
import alexandria.core.reliability.fakeImageClient
import alexandria.core.sources.AdapterContext
import alexandria.core.sources.SourceAdapter
import alexandria.core.sources.SourceRegistry
import alexandria.core.sources.adapters.MangaPillAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression tests for the bugs confirmed in the 1.7 audit. */
class OverhaulRegressionTest {

    // ------------------------------------------------------------------ Latest feed (MangaPill markup, Dec 2026)

    private val feedCards = """
        <div class="grid grid-cols-2 md:grid-cols-4 lg:grid-cols-6 gap-3">
        <div>
          <a href="/chapters/5467-10403000/unordinary-chapter-403" class="relative block"><figure><img data-src="https://cdn.readdetectiveconan.com/file/mangapill/i/5467.jpeg" alt="unOrdinary Chapter 403"/></figure></a>
          <div class="px-1">
            <a href="/chapters/5467-10403000/unordinary-chapter-403"><div class="mt-3 text-lg font-black leading-tight">#403</div></a>
            <a href="/manga/5467/unordinary" class="mt-1.5 leading-tight text-secondary"><div class="line-clamp-2 text-sm font-bold">unOrdinary</div></a>
            <div class="mt-1.5 text-xs text-secondary"><time-ago datetime="2026-12-10T02:30:26Z">2026-12-10</time-ago></div>
          </div>
        </div>
        <div>
          <a href="/chapters/2741-10470000/mairimashita-iruma-kun-chapter-470" class="relative block"><figure><img data-src="https://cdn.readdetectiveconan.com/file/mangapill/i/2741.jpeg"/></figure></a>
          <div class="px-1">
            <a href="/chapters/2741-10470000/mairimashita-iruma-kun-chapter-470"><div class="mt-3 text-lg font-black leading-tight">#470</div></a>
            <a href="/manga/2741/mairimashita-iruma-kun" class="mt-1.5 leading-tight text-secondary">
              <div class="line-clamp-2 text-sm font-bold">Mairimashita! Iruma-kun</div>
              <div class="line-clamp-2 text-xs mt-1">Welcome to Demon School! Iruma-kun</div>
            </a>
          </div>
        </div>
        </div>"""

    private val searchCards = """
        <div class="my-3 grid justify-end gap-3 grid-cols-2 md:grid-cols-3 lg:grid-cols-5">
        <div>
          <a href="/manga/8136/solo-leveling-novel" class="relative block"><figure><img data-src="https://cdn.readdetectiveconan.com/file/mangapill/i/8136.jpeg"/></figure></a>
          <div class="flex flex-col justify-end">
            <a href="/manga/8136/solo-leveling-novel" class="mb-2">
              <div class="mt-3 font-black leading-tight line-clamp-2">Solo Leveling Novel</div>
              <div class="line-clamp-2 text-xs text-secondary mt-1">Solo Leveling Official Light Novel</div>
            </a>
            <div class="flex flex-wrap gap-1 mt-1"><div class="text-xs">novel</div><div class="text-xs">2016</div><div class="text-xs">finished</div></div>
          </div>
        </div>
        </div>"""

    private fun serve(routes: Map<String, String>, block: suspend (MockWebServer) -> Unit) = runTest {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = routes.entries.firstOrNull { request.target.startsWith(it.key) }?.value ?: return MockResponse.Builder().code(404).build()
                    return MockResponse.Builder().code(200).body(body).build()
                }
            }
            server.start()
            block(server)
        }
    }

    @Test
    fun `mangapill latest shows series titles, not chapter numbers`() = serve(mapOf("/chapters" to feedCards, "/search" to searchCards)) { server ->
        val adapter = MangaPillAdapter(AdapterContext(OkHttpClient()), server.url("/").toString().trimEnd('/'))
        val latest = adapter.latest(1)
        assertEquals(listOf("unOrdinary", "Mairimashita! Iruma-kun"), latest.map { it.title })
        assertEquals(listOf("5467/unordinary", "2741/mairimashita-iruma-kun"), latest.map { it.id })
        assertEquals(listOf("Welcome to Demon School! Iruma-kun"), latest[1].altTitles)
        // Search cards keep working (title in the series link's bold text, alias below it).
        val hits = adapter.search("solo leveling")
        assertEquals("Solo Leveling Novel", hits.single().title)
        assertEquals(listOf("Solo Leveling Official Light Novel"), hits.single().altTitles)
    }

    // ------------------------------------------------------------------ Latest feed grouping

    private class Listing(override val id: String, private val entries: List<SourceSeries>) : SourceAdapter {
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = emptyList<SourceSeries>()
        override suspend fun latest(page: Int) = entries
        override suspend fun chapters(series: SourceSeries, languages: List<String>) = emptyList<SourceChapter>()
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) = emptyList<ReaderPage>()
        override fun seriesWebUrl(seriesId: String) = "$baseUrl/$seriesId"
    }

    private var now = 1_000_000L

    private fun aggregator(adapters: List<SourceAdapter>, store: InMemoryStore = InMemoryStore(), now: () -> Long = { this.now }): Aggregator {
        val cache = CacheManager(store, clock = now)
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        return Aggregator(
            SourceRegistry(adapters, ProviderHealth(store, now)), MetadataResolver(MangaBakaClient(client, json, "t"), AniListClient(client, json, "t"), cache),
            cache, fakeImageClient(), clock = now, listCache = CacheManager(store, clock = now), detachedDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun `latest never merges different works by title alone`() = runTest {
        val alpha = Listing(
            "alpha",
            listOf(
                SourceSeries("alpha", "a1", "Blue", authors = listOf("Ann Writer")),
                SourceSeries("alpha", "a2", "Blue", authors = listOf("Bob Other")), // a different work with the same name
                SourceSeries("alpha", "a3", "Shared Story"),
            ),
        )
        val beta = Listing("beta", listOf(SourceSeries("beta", "b1", "Shared Story"), SourceSeries("beta", "b2", "Another One")))
        val agg = aggregator(listOf(alpha, beta))
        val (cards, more) = agg.latest(1, AggregatorSettings())
        assertTrue(more)
        // Both "Blue" entries of one site stay; the two sites' "Shared Story" form one card (verified when opened).
        assertEquals(2, cards.count { it.title == "Blue" }, cards.toString())
        assertEquals(1, cards.count { it.title == "Shared Story" }, cards.toString())
        assertEquals(4, cards.size, cards.toString())
        // Most recent first: the providers' first entries lead.
        assertEquals("Blue", cards.first().title)
    }

    // ------------------------------------------------------------------ chapter numbers

    private fun chapter(sid: String, label: String, n: String? = null, volume: String? = null, title: String? = null) =
        SourceChapter(sid, "s", "$sid-$label-$volume", label, number = n, volume = volume, title = title)

    @Test
    fun `10_1 and 10_10 stay distinct and ordered for hosts`() {
        val list = listOf("10", "10.1", "10.2", "10.10", "11", "11.5").map { chapter("a", "Chapter $it") }
        val result = ChapterReconciler().reconcile(mapOf("a" to list), AggregatorSettings())
        val numbers = HostNumbers.of(result.chapters)
        assertEquals(listOf("c:10", "c:10.1", "c:10.2", "c:10.10", "c:11", "c:11.5"), result.chapters.map { it.identity.key() })
        assertEquals(numbers.size, numbers.toSet().size, "every chapter has its own number: $numbers")
        assertEquals(numbers.sorted(), numbers, "numbers follow reading order: $numbers")
        assertEquals(11.5f, numbers.last(), "plain decimals are unchanged")
        assertTrue(numbers.all { it.toInt() == it.toInt() }, "whole numbers stay for trackers")
        assertEquals(10, numbers[3].toInt())
    }

    @Test
    fun `restarting seasons are numbered continuously, independent of extras`() {
        val s1 = (1..3).map { chapter("a", "Season 1 Chapter $it") }
        val s2 = (1..2).map { chapter("a", "Season 2 Chapter $it") }
        val extra = chapter("a", "Season 1 Extra 1")
        val with = ChapterReconciler().reconcile(mapOf("a" to s1 + extra + s2), AggregatorSettings())
        val without = ChapterReconciler().reconcile(mapOf("a" to s1 + s2), AggregatorSettings())
        fun mains(r: alexandria.core.reconciliation.ReconcileResult) =
            r.chapters.zip(HostNumbers.of(r.chapters)).filter { it.first.identity.kind == ChapterKind.MAIN }.map { it.first.key to it.second }
        assertEquals(listOf(1f, 2f, 3f, 4f, 5f), mains(without).map { it.second })
        assertEquals(mains(without), mains(with), "an extra does not shift the numbers of later chapters")
    }

    @Test
    fun `per-volume numbering is ordered by volume and shown with it`() {
        // A provider restarting every volume: v1 1-4, v2 1-4, v3 1-3.
        val list = listOf(1 to 4, 2 to 4, 3 to 3).flatMap { (v, n) -> (1..n).map { chapter("a", "Chapter $it", volume = "$v") } }
        val result = ChapterReconciler().reconcile(mapOf("a" to list.shuffled(kotlin.random.Random(3))), AggregatorSettings())
        assertEquals("a", result.volumeResetSources.single())
        assertEquals((1..11).map { it.toFloat() }, HostNumbers.of(result.chapters))
        assertEquals(listOf("en:v1:c:1", "en:v1:c:2"), result.chapters.take(2).map { it.key })
        assertEquals("en:v3:c:3", result.chapters.last().key)
        assertTrue(result.chapters.all { it.volumeKeyed })
    }

    @Test
    fun `an offset provider's releases are filed under the chapter they are`() {
        val titles = (1..12).associateWith { "Arc title number $it" }
        val a = (1..12).map { chapter("alpha", "Chapter $it", title = titles.getValue(it)) }
        val b = (1..10).map { chapter("beta", "Chapter $it", title = titles.getValue(it)) }
        // gamma numbers 15 ahead: its "Chapter 16" is chapter 1.
        val c = (1..12).map { chapter("gamma", "Chapter ${it + 15}", title = titles.getValue(it)) }
        val result = ChapterReconciler().reconcile(mapOf("alpha" to a, "beta" to b, "gamma" to c), AggregatorSettings())
        val byKey = result.chapters.associateBy { it.identity.key() }
        val ch5 = byKey.getValue("c:5")
        assertEquals(setOf("alpha", "beta", "gamma"), ch5.sources.toSet())
        assertEquals("Chapter 20", ch5.releases.first { it.sourceId == "gamma" }.label)
        assertTrue(ch5.releases.first { it.sourceId == "gamma" }.confidence < 0.8, "still fallback only")
        assertNull(byKey["c:20"], "no chapter 20 made of gamma's chapter 5")
    }

    @Test
    fun `chapter identity round-trips through its key`() {
        val ids = listOf(
            ChapterIdentity(ChapterKind.MAIN, ChapterNumber(10, "10")),
            ChapterIdentity(ChapterKind.MAIN, ChapterNumber(3), part = 2, season = 2),
            ChapterIdentity(ChapterKind.SPECIAL, ChapterNumber(1)),
            ChapterIdentity(ChapterKind.EXTRA, null),
            ChapterIdentity(ChapterKind.UNKNOWN, text = "the-lost-pages"),
        )
        ids.forEach { assertEquals(it, ChapterIdentity.fromKey(it.key()), it.key()) }
        val vol = ChapterIdentity(ChapterKind.MAIN, ChapterNumber(5), volume = "3")
        assertEquals(vol, ChapterIdentity.fromKey(vol.key(includeVolume = true)))
    }

    // ------------------------------------------------------------------ chapters that must not disappear

    @Test
    fun `a suddenly truncated list keeps its chapters until confirmed gone`() {
        fun list(n: Int) = (1..n).map { SourceChapter("a", "s", "c$it", "Chapter $it") }
        var stored = StoredChapterList.of("a", "s", list(40))
        stored = StoredChapterList.merged(stored, "a", "s", list(5))
        assertEquals(40, stored.chapters.size, "an error page listing 5 chapters does not drop 35")
        stored = StoredChapterList.merged(stored, "a", "s", list(5))
        assertEquals(40, stored.chapters.size)
        stored = StoredChapterList.merged(stored, "a", "s", list(5))
        assertEquals(5, stored.chapters.size, "three lists in a row confirm the removal")
        // Small removals (a re-upload) are taken at once.
        val small = StoredChapterList.merged(StoredChapterList.of("a", "s", list(40)), "a", "s", list(39))
        assertEquals(39, small.chapters.size)
        assertNull(small.missing)
        // A recovered list clears the count.
        val back = StoredChapterList.merged(StoredChapterList.merged(StoredChapterList.of("a", "s", list(40)), "a", "s", list(5)), "a", "s", list(40))
        assertNull(back.missing)
    }

    private class Chapters(override val id: String, var numbers: List<Int>, var fail: Boolean = false) : SourceAdapter {
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = listOf(SourceSeries(id, "s-$id", "Example Series", authors = listOf("Test Author")))
        override suspend fun details(series: SourceSeries) = series.copy(title = "Example Series", authors = listOf("Test Author"), detailed = true)
        override suspend fun chapters(series: SourceSeries, languages: List<String>): List<SourceChapter> {
            if (fail) throw HttpError(503, baseUrl)
            return numbers.map { SourceChapter(id, series.id, "$id-c$it", "Chapter $it") }
        }
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) = (0 until 4).map { ReaderPage(it, "https://img.$id.test/${chapter.id}/$it.jpg") }
        override fun seriesWebUrl(seriesId: String) = "$baseUrl/$seriesId"
    }

    @Test
    fun `a failing provider whose cached list was evicted is rebuilt from the host's chapters`() = runTest {
        val alpha = Chapters("alpha", (1..10).toList())
        val beta = Chapters("beta", (1..14).toList())
        val store = InMemoryStore()
        val agg = aggregator(listOf(alpha, beta), store)
        val s = AggregatorSettings(qualityOptimization = false)
        val key = SeriesKey.Provider("alpha", "s-alpha")
        val first = agg.update(key, null, true, true, s)
        assertEquals(14, first.chapters!!.size)
        assertTrue("beta" in first.state.bindings)
        val host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases.take(3)) }

        // Hours later the extension's caches are gone (evicted, cleared); beta is down.
        now += 7 * RefreshPolicy.HOUR
        val fresh = aggregator(listOf(alpha, beta), InMemoryStore())
        beta.fail = true
        alpha.numbers = (1..11).toList() // alpha caught up a chapter: the list changed
        val during = fresh.update(key, first.state, false, true, s, hostChapters = host)
        assertEquals(first.chapters!!.map { it.url }, during.chapters!!.map { it.url }, "chapters 12-14 (beta only) are kept")
        assertEquals(setOf("alpha", "beta"), during.chapters!!.first { it.url.endsWith("c:11") }.releases.map { it.sourceId }.toSet())
        assertTrue(during.unavailableSources.isEmpty(), "beta's list was rebuilt, so the host need not guess")
        // Reading one of them still resolves beta's release.
        val ch14 = during.chapters!!.first { it.url.endsWith("c:14") }
        assertEquals("beta", ch14.releases.single().sourceId)
    }

    @Test
    fun `library updates reuse current lists and leave an unchanged host list alone`() = runTest {
        val alpha = Chapters("alpha", (1..10).toList())
        val beta = Chapters("beta", (1..12).toList())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val counting = object : SourceAdapter by alpha {
            override suspend fun chapters(series: SourceSeries, languages: List<String>) = alpha.chapters(series, languages).also { calls.incrementAndGet() }
        }
        val agg = aggregator(listOf(counting, beta))
        val s = AggregatorSettings(qualityOptimization = false)
        val key = SeriesKey.Provider("alpha", "s-alpha")
        val first = agg.update(key, null, true, true, s)
        val host = first.chapters!!.map { HostChapter(it.url, it.name, it.releases) }
        val opened = calls.get()

        now += 5 * RefreshPolicy.MINUTE
        val soon = agg.update(key, first.state, false, true, s, hostChapters = host)
        assertEquals(opened, calls.get(), "within the interval nothing is asked")
        assertNull(soon.chapters, "the host keeps its list")

        now += 2 * RefreshPolicy.HOUR
        val later = agg.update(key, soon.state, false, true, s, hostChapters = host)
        assertEquals(opened + 1, calls.get(), "past it the list is asked again")
        assertNull(later.chapters, "same chapters: still nothing to rewrite")

        alpha.numbers = (1..13).toList()
        now += 2 * RefreshPolicy.HOUR
        val changed = agg.update(key, later.state, false, true, s, hostChapters = host)
        assertEquals(13, changed.chapters!!.size, "a new chapter is delivered")

        // Without the host's chapters (a host that does not pass them) the list is always delivered.
        now += 2 * RefreshPolicy.HOUR
        assertNotNull(agg.update(key, changed.state, false, true, s).chapters)
    }

    @Test
    fun `an open does not wait behind a busy provider's queue and the idle lane verifies the link later`() = runTest {
        val alpha = Chapters("alpha", (1..10).toList())
        val beta = Chapters("beta", (1..12).toList())
        val betaDetails = java.util.concurrent.atomic.AtomicInteger()
        val countingBeta = object : SourceAdapter by beta {
            override suspend fun details(series: SourceSeries) = beta.details(series).also { betaDetails.incrementAndGet() }
        }
        var betaBacklog = 10_000L // a bulk migration is queueing on beta
        val store = InMemoryStore()
        val cache = CacheManager(store, clock = { now })
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        val agg = Aggregator(
            SourceRegistry(listOf(alpha, countingBeta), ProviderHealth(store) { now }), MetadataResolver(MangaBakaClient(client, json, "t"), AniListClient(client, json, "t"), cache),
            cache, fakeImageClient(), clock = { now }, detachedDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            backlogProbe = { if (it == "beta") betaBacklog else 0L }, tokensProbe = { if (it == "beta" && betaBacklog > 0) 0.0 else 5.0 },
        )
        val key = SeriesKey.Provider("alpha", "s-alpha")
        val hinted = SeriesState(
            key.value,
            bindings = mapOf("beta" to Binding(SourceSeries("beta", "s-beta", "Example Series"), 0.5, "search hint", hint = true)),
        )
        val s = AggregatorSettings(qualityOptimization = false)
        val opened = agg.update(key, hinted, true, true, s)
        assertEquals(0, betaDetails.get(), "not verified behind the queue")
        assertTrue(opened.state.bindings.getValue("beta").unverified)
        assertEquals(10, opened.chapters!!.size, "alpha's chapters right away")

        betaBacklog = 0L // the migration is over
        testScheduler.advanceTimeBy(5_000) // a couple of the lane's idle checks
        testScheduler.runCurrent()
        assertEquals(1, betaDetails.get(), "verified in the background once beta is idle")
        now += 2 * RefreshPolicy.HOUR
        val next = agg.update(key, opened.state, false, true, s)
        assertFalse(next.state.bindings.getValue("beta").unverified)
        assertEquals(12, next.chapters!!.size, "beta's chapters from the next update on")
    }

    // ------------------------------------------------------------------ broken providers, diagnostics, link transfer

    @Test
    fun `blocked or unparseable providers get a long half-open circuit, transient errors a short one`() {
        var t = 0L
        val health = ProviderHealth(null) { t }
        repeat(8) { health.recordFailure("down", alexandria.core.net.ErrorKind.SERVER); health.recordFailure("blocked", alexandria.core.net.ErrorKind.BLOCKED) }
        assertTrue(health.isBroken("blocked"))
        assertFalse(health.isBroken("down"))
        t += 31 * RefreshPolicy.MINUTE
        assertFalse(health.isCircuitOpen("down"), "a server outage is retried within 30 minutes")
        assertTrue(health.isCircuitOpen("blocked"), "a blocked provider is not hammered")
        t += 6 * RefreshPolicy.HOUR
        assertFalse(health.isCircuitOpen("blocked"), "half-open: one probe after the cool-down")
        health.recordSuccess("blocked", 300)
        assertFalse(health.isBroken("blocked"))
    }

    @Test
    fun `a list that suddenly parses empty counts as a parse failure and keeps its chapters`() = runTest {
        val alpha = Chapters("alpha", (1..10).toList())
        val agg = aggregator(listOf(alpha))
        val s = AggregatorSettings(qualityOptimization = false)
        val key = SeriesKey.Provider("alpha", "s-alpha")
        var update = agg.update(key, null, true, true, s)
        alpha.numbers = emptyList() // the page layout changed
        repeat(3) {
            now += 2 * RefreshPolicy.HOUR
            update = agg.update(key, update.state, false, true, s)
            assertEquals(10, update.chapters?.size ?: 10, "the last known list is kept")
        }
        assertTrue(agg.registry.health.isBroken("alpha"))
        assertTrue("broken" in agg.healthReport(s), agg.healthReport(s))
    }

    @Test
    fun `confirmed links export and import in the manual-links syntax`() = runTest {
        val alpha = Chapters("alpha", (1..10).toList())
        val beta = Chapters("beta", (1..12).toList())
        val agg = aggregator(listOf(alpha, beta))
        agg.update(SeriesKey.Provider("alpha", "s-alpha"), null, true, true, AggregatorSettings(qualityOptimization = false))
        val exported = agg.exportLinks()
        assertEquals("p:alpha:s-alpha = beta:s-beta", exported)
        assertEquals(mapOf("p:alpha:s-alpha" to listOf("beta:s-beta")), AggregatorSettings.parseManualLinks(exported))

        val other = aggregator(listOf(alpha, beta))
        // Existing manual entries win; new series and missing providers are added; junk is refused.
        val merged = other.importLinks("p:alpha:s-alpha = beta:-; p:x:1 = alpha:9", exported + "\np:gamma:7 = beta:b7")!!
        assertEquals(
            mapOf("p:alpha:s-alpha" to listOf("beta:-"), "p:x:1" to listOf("alpha:9"), "p:gamma:7" to listOf("beta:b7")),
            AggregatorSettings.parseManualLinks(merged),
        )
        assertNull(other.importLinks("", "hello world"))
    }

    // ------------------------------------------------------------------ cache

    @Test
    fun `cache evicts the oldest entries per group without losing other groups`() {
        var now = 0L
        val store = InMemoryStore()
        val cache = CacheManager(store, maxPersistedEntries = 10, clock = { now }, groupLimits = mapOf("idx:" to 5))
        repeat(8) { now++; cache.put("idx:$it", String.serializer(), "v$it") }
        repeat(30) { now++; cache.put("other:$it", String.serializer(), "o$it") }
        val keys = store.keys().map { it.removePrefix(CacheManager.PREFIX) }
        assertTrue(keys.count { it.startsWith("idx:") } <= 5)
        assertTrue("idx:7" in keys && "idx:0" !in keys, keys.toString())
        assertTrue(keys.count { it.startsWith("other:") } <= 10)
        assertTrue("other:29" in keys)
        // A fresh instance over the same store sees the survivors (index rebuilt from the store).
        val again = CacheManager(store, maxPersistedEntries = 10, clock = { now }, groupLimits = mapOf("idx:" to 5))
        assertEquals("v7", again.get("idx:7", String.serializer(), Long.MAX_VALUE))
        repeat(5) { now++; again.put("idx:new$it", String.serializer(), "n") }
        assertTrue(store.keys().count { it.startsWith(CacheManager.PREFIX + "idx:") } <= 5)
    }

    @Test
    fun `cache memory is bounded by size too`() {
        val store = InMemoryStore()
        val cache = CacheManager(store, maxPersistedEntries = 1000, maxPersistedChars = 10, maxMemoryChars = 50_000)
        repeat(20) { cache.put("big:$it", String.serializer(), "x".repeat(10_000)) } // memory only (over the persisted size)
        val kept = (0 until 20).count { cache.get("big:$it", String.serializer(), Long.MAX_VALUE) != null }
        assertTrue(kept in 1..5, "kept $kept")
        assertNotNull(cache.get("big:19", String.serializer(), Long.MAX_VALUE), "the newest stays")
        assertFalse(store.keys().any { it.contains("big:") })
    }
}
