package alexandria.core

import alexandria.core.cache.CacheManager
import alexandria.core.refresh.FeedEntry
import alexandria.core.refresh.FeedPage
import alexandria.core.cache.ChapterRetention
import alexandria.core.cache.InMemoryStore
import alexandria.core.cache.KeyValueStore
import alexandria.core.config.AggregatorSettings
import alexandria.core.metadata.AniListClient
import alexandria.core.metadata.MangaBakaClient
import alexandria.core.metadata.MetadataResolver
import alexandria.core.model.ContentKind
import alexandria.core.model.PublicationStatus
import alexandria.core.model.ReaderPage
import alexandria.core.model.SourceChapter
import alexandria.core.model.SourceSeries
import alexandria.core.net.HttpError
import alexandria.core.net.RateLimiter
import alexandria.core.ranking.ProviderHealth
import alexandria.core.reconciliation.Release
import alexandria.core.reliability.fakeImageClient
import alexandria.core.sources.SourceAdapter
import alexandria.core.sources.SourceRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

/**
 * Controlled library-scale simulation (opt-in: `LOA_SCALE=1 ./gradlew :core:test --tests '*LibraryScaleBenchmark*'`,
 * sizes via `LOA_SCALE_SIZES=100,500`, JSON results to `LOA_SCALE_OUT`).
 *
 * A synthetic world of N series spread over six simulated providers, each with its own latency and rate limit, chapter
 * lists that lag each other, gaps, decoys (a different work with the same title on a provider that does not carry the
 * series) and publication activity (weekly, monthly, finished). Everything runs in virtual time, so "time" below is the
 * network-bound time the operation takes given those latencies and limits; CPU time is measured separately.
 *
 * Host behaviour modelled after Mihon: a bulk migration searches 4 titles at a time and opens each match; a library
 * update refreshes the source's entries one at a time, passing the stored memo and chapters back; chapters missing
 * from a refresh are dropped unless the extension's outage retention keeps them.
 */
class LibraryScaleBenchmark {

    // ------------------------------------------------------------------ simulated world

    private class Series(
        val index: Int,
        val title: String,
        val author: String,
        val year: Int,
        val carriers: List<String>,
        /** Release time of each chapter (1-based number -> time it first appears on the fastest carrier). */
        val releases: List<Long>,
        val status: PublicationStatus,
        /** Hours each carrier lags the fastest one. */
        val lag: Map<String, Long>,
        /** Chapter numbers each carrier never lists. */
        val gaps: Map<String, Set<Int>>,
        val decoyOn: String?,
    ) {
        fun visible(provider: String, n: Int, at: Long): Boolean =
            n !in gaps[provider].orEmpty() && releases[n - 1] + lag.getValue(provider) * HOUR <= at

        fun truth(at: Long): Set<Int> = (1..releases.size).filter { n -> carriers.any { visible(it, n, at) } }.toSet()

        /** When chapter [n] first appeared on any of [on] (null: on none of them). */
        fun firstSeen(n: Int, on: Collection<String>): Long? =
            on.filter { it in carriers && n !in gaps[it].orEmpty() }.minOfOrNull { releases[n - 1] + lag.getValue(it) * HOUR }
    }

    private class World(n: Int, seed: Int, private val start: Long) {
        val providers = listOf("alpha", "beta", "gamma", "delta", "epsilon", "zeta")
        val series: List<Series>

        init {
            val r = Random(seed)
            series = (0 until n).map { i ->
                val carriers = providers.shuffled(r).take(2 + r.nextInt(4)).sortedBy { providers.indexOf(it) }
                val kind = r.nextInt(10)
                val (status, cadenceDays) = when {
                    kind < 4 -> PublicationStatus.ONGOING to 7L
                    kind < 7 -> PublicationStatus.ONGOING to 30L
                    else -> PublicationStatus.COMPLETED to 0L
                }
                val count = 10 + (r.nextDouble().let { it * it } * 390).toInt()
                // Finished series ended a while ago; ongoing ones continue past the start (future releases appear later).
                val lastPast = if (cadenceDays == 0L) start - (30 + r.nextInt(700)) * DAY else start - r.nextLong(0, cadenceDays * DAY)
                val step = if (cadenceDays == 0L) 7 * DAY else cadenceDays * DAY
                // Real schedules are irregular: a release lands up to a quarter of the cadence early or a third late
                // (LOA_SCALE_REGULAR=1 restores exactly periodic releases, as in the first benchmarks).
                fun jitter(): Long = if (cadenceDays == 0L || REGULAR) 0L else r.nextLong(-step / 4, step * 35 / 100)
                val past = (0 until count).map { k -> lastPast - (count - 1 - k) * step + if (k == count - 1) 0L else jitter() }
                // One in six upcoming releases comes early (a bonus chapter, a double release, a schedule change): 15–60 %
                // of the usual gap after the previous one, where a cadence-based schedule does not expect it.
                val future = if (cadenceDays == 0L) emptyList() else {
                    var prev = lastPast
                    (1..(10 * DAY / step + 2).toInt()).map {
                        val early = !REGULAR && r.nextInt(6) == 0
                        (if (early) prev + (step * (15 + r.nextInt(46))) / 100 else maxOf(prev + step / 3, lastPast + it * step + jitter())).also { t -> prev = t }
                    }
                }
                val lag = carriers.associateWith { if (it == carriers.first()) 0L else r.nextLong(0, 13) }
                val gaps = carriers.associateWith { if (r.nextInt(5) == 0) (1..count).shuffled(r).take(1 + r.nextInt(3)).toSet() else emptySet() }
                val decoy = providers.filter { it !in carriers }.takeIf { r.nextInt(20) == 0 }?.randomOrNull(r)
                Series(i, titleOf(i), "Author ${titleOf(i * 7 + 3).substringAfterLast(' ')}", 1995 + r.nextInt(30), carriers, past + future, status, lag, gaps, decoy)
            }
        }

        private val byId = series.associateBy { "w${it.index}" }

        fun series(id: String): Series? = byId[id.removePrefix("d")]

        companion object {
            private val SYL = listOf("ka", "ro", "vel", "mi", "tan", "zu", "lo", "rei", "shi", "no", "gar", "ven", "do", "ri", "su", "mor")
            fun titleOf(i: Int): String {
                var x = i + 17
                val w1 = buildString { repeat(3) { append(SYL[x % SYL.size]); x /= SYL.size } }
                val w2 = buildString { repeat(2) { append(SYL[(x + it * 5) % SYL.size]); x /= 3 } }
                return "The ${w1.replaceFirstChar { it.uppercase() }} of ${w2.replaceFirstChar { it.uppercase() }}"
            }
        }
    }

    /** Request counters per kind for one simulated provider. */
    private class Counters {
        val search = AtomicLong(); val details = AtomicLong(); val chapters = AtomicLong(); val pages = AtomicLong()
        val listing = AtomicLong(); val unchangedLists = AtomicLong(); val repeatSearch = AtomicLong()
        fun total() = search.get() + details.get() + chapters.get() + pages.get() + listing.get()
    }

    private class SimProvider(
        override val id: String,
        private val world: World,
        private val now: () -> Long,
        private val latencyMs: Long,
        permits: Int,
        periodMs: Long,
    ) : SourceAdapter {
        override val name = id
        override val baseUrl = "https://$id.sim"
        override val languages: Set<String>? = setOf("en")
        val limiter = RateLimiter(permits, periodMs, key = "sim-$id", clock = now)
        val counters = Counters()
        var down = false
        private val lastList = ConcurrentHashMap<String, Int>()
        /** Time each request waited for a rate-limit token (kind, ms). */
        var onQueue: (String, Long) -> Unit = { _, _ -> }
        private val queries: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private suspend fun request(counter: AtomicLong, factor: Double = 1.0, kind: String = "") {
            counter.incrementAndGet()
            val t0 = now()
            limiter.acquire()
            onQueue(kind, now() - t0)
            delay((latencyMs * factor).toLong())
        }

        private fun entry(s: Series, decoy: Boolean = false) = SourceSeries(
            id, if (decoy) "dw${s.index}" else "w${s.index}", s.title, coverUrl = "https://img.$id.sim/c/${s.index}${if (decoy) "d" else ""}.jpg",
        )

        override suspend fun search(query: String): List<SourceSeries> {
            if (!queries.add(query.trim().lowercase())) {
                counters.repeatSearch.incrementAndGet()
                if (System.getenv("LOA_SCALE_TRACE") == "1" && now() > 1_800_000_000_000L + 3_600_000L) println("REPEAT $id '$query' at ${(now() - 1_800_000_000_000L) / 3_600_000.0}h " + Throwable().stackTrace.map { it.methodName }.filter { !it.startsWith("invoke") && !it.contains("$") }.take(12))
            }
            request(counters.search, 1.4, "search")
            val words = query.lowercase().split(' ').filter { it.length > 2 }
            return world.series.asSequence().filter { s -> words.all { it in s.title.lowercase() } }
                .flatMap { s -> listOfNotNull(entry(s).takeIf { id in s.carriers }, entry(s, decoy = true).takeIf { s.decoyOn == id }) }
                .take(20).toList()
        }

        override suspend fun details(series: SourceSeries): SourceSeries {
            request(counters.details, kind = "details")
            val s = world.series(series.id) ?: return series
            val decoy = series.id.startsWith("d")
            return series.copy(
                title = s.title, authors = listOf(if (decoy) "Someone Else" else s.author), year = if (decoy) s.year - 12 else s.year,
                kind = ContentKind.MANGA, status = s.status, description = "Synthetic series ${s.index}", detailed = true,
            )
        }

        override suspend fun chapters(series: SourceSeries, languages: List<String>): List<SourceChapter> {
            request(counters.chapters, kind = "chapters")
            if (down) throw HttpError(503, "$baseUrl/${series.id}")
            val s = world.series(series.id) ?: return emptyList()
            if (series.id.startsWith("d")) return listOf(SourceChapter(id, series.id, "x1", "Chapter 1"))
            val at = now()
            val list = (1..s.releases.size).filter { s.visible(id, it, at) }.map { n ->
                SourceChapter(id, series.id, "${s.index}-$n", "Chapter $n", uploadedAt = s.releases[n - 1] + s.lag.getValue(id) * HOUR)
            }
            val h = list.size * 31 + (list.lastOrNull()?.id?.hashCode() ?: 0)
            if (lastList.put(series.id, h) == h) counters.unchangedLists.incrementAndGet()
            return list
        }

        /** Half the providers publish a "latest updates" feed (as MangaPill's /chapters and WeebCentral's latest do). */
        val hasFeed = id in FEED_PROVIDERS

        override suspend fun updates(page: Int): FeedPage? {
            if (!hasFeed) return null
            request(counters.listing)
            if (down) throw HttpError(503, "$baseUrl/updates")
            val at = now()
            val all = world.series.asSequence().filter { id in it.carriers }.mapNotNull { s ->
                val lag = s.lag.getValue(id) * HOUR
                (1..s.releases.size).lastOrNull { s.visible(id, it, at) }?.let { n -> FeedEntry("w${s.index}", s.releases[n - 1] + lag) }
            }.sortedByDescending { it.updatedAt }.toList()
            val from = (page - 1) * FEED_PAGE
            return FeedPage(all.drop(from).take(FEED_PAGE), all.size > from + FEED_PAGE)
        }

        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean): List<ReaderPage> {
            request(counters.pages, kind = "pages")
            return (0 until 20).map { ReaderPage(it, "https://img.$id.sim/${chapter.id}/$it.jpg") }
        }

        override suspend fun latest(page: Int): List<SourceSeries> {
            request(counters.listing)
            val at = now()
            return world.series.filter { id in it.carriers }.sortedByDescending { s -> s.releases.filter { it + s.lag.getValue(id) * HOUR <= at }.maxOrNull() ?: 0 }
                .drop((page - 1) * 30).take(30).map { entry(it) }
        }

        override fun seriesWebUrl(seriesId: String) = "$baseUrl/$seriesId"
    }

    /** Counts what reaches persistent storage; [rewrittenChars] models SharedPreferences rewriting its whole file per write. */
    private class MeasuredStore : KeyValueStore {
        private val inner = InMemoryStore()
        val puts = AtomicLong()
        val rewrittenChars = AtomicLong()
        private val size = AtomicLong()
        val nanos = AtomicLong()
        override fun get(key: String): String? { val t = System.nanoTime(); return inner.get(key).also { nanos.addAndGet(System.nanoTime() - t) } }
        override fun put(key: String, value: String) {
            val t = System.nanoTime()
            try { putNow(key, value) } finally { nanos.addAndGet(System.nanoTime() - t) }
        }
        private fun putNow(key: String, value: String) {
            size.addAndGet(value.length.toLong() - (inner.get(key)?.length ?: 0))
            inner.put(key, value)
            puts.incrementAndGet()
            rewrittenChars.addAndGet(size.get())
        }
        override fun remove(key: String) { inner.get(key)?.let { size.addAndGet(-it.length.toLong()) }; inner.remove(key) }
        override fun keys() = inner.keys()
        fun chars() = size.get()
    }

    // ------------------------------------------------------------------ host model

    private class HostChapter(val url: String, val releases: List<Release>)

    private class HostEntry(val key: SeriesKey, val title: String, var memo: SeriesState?, var chapters: List<HostChapter>)

    private class Phase(val name: String) {
        var virtualMs = 0L
        var cpuMs = 0L
        var requests = 0L
        val byKind = LinkedHashMap<String, Long>()
        val extra = LinkedHashMap<String, Any>()
        /** Per measured step: count, median, p90, max and total ms (JSON objects). */
        val profile = LinkedHashMap<String, String>()
        fun json(): String = buildString {
            append("{\"name\":\"").append(name).append("\",\"virtualMs\":").append(virtualMs).append(",\"cpuMs\":").append(cpuMs)
            append(",\"requests\":").append(requests)
            byKind.forEach { (k, v) -> append(",\"").append(k).append("\":").append(v) }
            extra.forEach { (k, v) -> append(",\"").append(k).append("\":").append(if (v is String) "\"$v\"" else v.toString()) }
            if (profile.isNotEmpty()) append(",\"profile\":{").append(profile.entries.joinToString(",") { (k, v) -> "\"$k\":$v" }).append('}')
            append('}')
        }
    }

    /** Step durations of the current phase: aggregator phases ("t.*"), rate-limit queue waits ("q.*"), reads ("read.*"). */
    private val prof = ConcurrentHashMap<String, MutableList<Long>>()

    private fun sample(key: String, ms: Long) {
        prof.getOrPut(key) { java.util.Collections.synchronizedList(mutableListOf()) } += ms
    }

    private suspend fun TestScope.measure(name: String, providers: List<SimProvider>, stores: List<MeasuredStore>, block: suspend (Phase) -> Unit): Phase {
        val p = Phase(name)
        val before = providers.map { listOf(it.counters.search.get(), it.counters.details.get(), it.counters.chapters.get(), it.counters.pages.get(), it.counters.listing.get(), it.counters.unchangedLists.get(), it.counters.repeatSearch.get()) }
        val storeNanos0 = stores.sumOf { it.nanos.get() }
        prof.clear()
        val v0 = testScheduler.currentTime
        val c0 = System.nanoTime()
        block(p)
        p.virtualMs = testScheduler.currentTime - v0
        p.cpuMs = (System.nanoTime() - c0) / 1_000_000
        val kinds = listOf("search", "details", "chapters", "pages", "listing", "unchangedLists", "repeatSearch")
        kinds.forEachIndexed { k, name -> p.byKind[name] = providers.indices.sumOf { i -> providers[i].counters.let { c -> listOf(c.search, c.details, c.chapters, c.pages, c.listing, c.unchangedLists, c.repeatSearch)[k].get() } - before[i][k] } }
        p.requests = kinds.take(5).sumOf { p.byKind.getValue(it) }
        p.extra["storeCpuMs"] = (stores.sumOf { it.nanos.get() } - storeNanos0) / 1_000_000
        prof.toSortedMap().forEach { (k, v) ->
            val xs = synchronized(v) { v.sorted() }
            if (xs.isNotEmpty()) p.profile[k] = "{\"n\":${xs.size},\"p50\":${xs[xs.size / 2]},\"p90\":${xs[xs.size * 9 / 10]},\"max\":${xs.last()},\"sum\":${xs.sum()}}"
        }
        return p
    }
    /** Aggregator log lines, summarised per kind when LOA_SCALE_DEBUG=1 (phase timings, fallbacks, discovery). */
    private val notes = ConcurrentHashMap<String, MutableList<Long>>()

    private fun note(message: String) {
        if (System.getenv("LOA_SCALE_TRACE") == "1") println("LOG $message")
        if (System.getenv("LOA_SCALE_DEBUG") != "1") return
        val timing = Regex("""^timing ([\w.]+): (\d+) ms""").find(message)
        val kind = timing?.groupValues?.get(1) ?: message.replace(Regex("""[\w-]*\d[\w-]*"""), "#").take(70)
        notes.getOrPut(kind) { java.util.Collections.synchronizedList(mutableListOf()) } += timing?.groupValues?.get(2)?.toLong() ?: 0L
    }

    private fun usedHeapMb(): Long {
        repeat(3) { System.gc(); Thread.sleep(50) }
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
    }

    @Test
    fun `library scale simulation`() {
        assumeTrue("set LOA_SCALE=1", System.getenv("LOA_SCALE") == "1")
        val sizes = System.getenv("LOA_SCALE_SIZES")?.takeIf { it.isNotBlank() }?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: listOf(100, 500, 1000, 2000)
        val results = sizes.map { run(it) }
        val out = "[\n" + results.joinToString(",\n") + "\n]\n"
        println(out)
        System.getenv("LOA_SCALE_OUT")?.takeIf { it.isNotBlank() }?.let { File(it).writeText(out) }
    }

    private fun run(n: Int): String {
        var out = ""
        runTest(timeout = 240.minutes) {
            val start = 1_800_000_000_000L
            var offset = 0L
            val now = { start + offset + testScheduler.currentTime }
            val world = World(n, seed = 42, start = start)
            val latencies = mapOf("alpha" to (250L to (5 to 1_000L)), "beta" to (450L to (3 to 6_000L)), "gamma" to (600L to (4 to 1_000L)),
                "delta" to (350L to (2 to 1_000L)), "epsilon" to (900L to (4 to 1_000L)), "zeta" to (500L to (3 to 1_000L)))
            val providers = world.providers.map { id -> latencies.getValue(id).let { (lat, rate) -> SimProvider(id, world, now, lat, rate.first, rate.second) } }
            providers.forEach { pr -> pr.onQueue = { kind, ms -> sample("q.$kind", ms); sample("q.$kind.${pr.id}", ms) } }
            val byId = providers.associateBy { it.id }
            val store = MeasuredStore()
            val listStore = MeasuredStore()
            val stores = listOf(store, listStore)
            val heap0 = usedHeapMb()
            val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
            val client = OkHttpClient()
            val json = Json { ignoreUnknownKeys = true }

            /** A process start: fresh in-memory state over the persisted stores (the providers' limiters carry on). */
            fun boot(): Triple<Aggregator, CacheManager, CacheManager> {
                val cache = CacheManager(
                    store, maxPersistedEntries = 250, clock = now,
                    groupLimits = mapOf("state:" to 400, "idx:" to 2000, "rej:" to 300, "cimg:" to 600, "cover:best:" to 400, "canon:" to 400, "aliases:" to 400, "vid:" to 600, "mk:" to 3000, "ex:" to 2000),
                )
                val lists = CacheManager(listStore, maxPersistedEntries = 48, maxPersistedChars = 150_000, clock = now)
                val agg = Aggregator(
                    SourceRegistry(providers, ProviderHealth(store, now)), MetadataResolver(MangaBakaClient(client, json, "t"), AniListClient(client, json, "t"), cache),
                    cache, fakeImageClient(), clock = now, listCache = lists, detachedDispatcher = dispatcher, log = ::note,
                    backlogProbe = { id -> byId[id]?.limiter?.backlogMs() ?: 0L }, tokensProbe = { id -> byId[id]?.limiter?.availableTokens() },
                    onTiming = { phase, ms -> sample("t.$phase", ms) },
                )
                return Triple(agg, cache, lists)
            }
            var (agg, cache, lists) = boot()
            val s = AggregatorSettings()
            val host = ConcurrentHashMap<Int, HostEntry>()
            val phases = mutableListOf<Phase>()

            fun record(e: HostEntry, update: SeriesUpdate) {
                e.memo = update.state
                val list = update.chapters ?: return
                val fresh = list.map { HostChapter(it.url, it.releases.take(3)) }
                // The extension keeps chapters of an unavailable provider only from the chapters the host passed it.
                val kept = if (HOST_CHAPTERS) ChapterRetention.keep(e.chapters, fresh.map { it.url }.toSet(), update.unavailableSources, { it.url }, { it.releases }) else emptyList()
                e.chapters = fresh + kept
            }

            fun chapterNumbers(e: HostEntry): Set<Int> = e.chapters.mapNotNull { c ->
                ChapterUrl.parse(c.url)?.second?.let { k -> Regex("""^en:c:(\d+)$""").find(k)?.groupValues?.get(1)?.toInt() }
            }.toSet()

            /**
             * [count] readers opening chapters (each a random chapter of a random library entry, about every
             * [everyMs]) until [stop] is set or each made [maxReads]. Latencies go to the profile ("read") and are returned.
             */
            fun readers(count: Int, everyMs: Long, maxReads: Int, stop: () -> Boolean): List<kotlinx.coroutines.Job> = (0 until count).map { k ->
                launch {
                    val r = Random(7 + k)
                    var made = 0
                    while (!stop() && made < maxReads) {
                        delay(everyMs / 2 + r.nextLong(everyMs))
                        if (stop()) break
                        val e = host.values.filter { it.chapters.isNotEmpty() }.randomOrNull(r) ?: continue
                        val c = e.chapters.random(r)
                        val t0 = testScheduler.currentTime
                        val ok = runCatching { agg.pages(c.url, c.releases.takeIf { HOST_CHAPTERS }, s) }.isSuccess
                        sample(if (ok) "read" else "read.failed", testScheduler.currentTime - t0)
                        if (System.getenv("LOA_SCALE_TRACE") == "1" && testScheduler.currentTime - t0 > 4_000) println("SLOWREAD ${testScheduler.currentTime - t0} ms ${c.url} releases=${c.releases.map { it.sourceId }} timings=${agg.lastTimings()}")
                        made++
                    }
                }
            }

            fun readStats(p: Phase) {
                val xs = prof["read"]?.let { synchronized(it) { it.sorted() } }.orEmpty()
                if (xs.isEmpty()) return
                p.extra["reads"] = xs.size
                p.extra["readMedianMs"] = xs[xs.size / 2]
                p.extra["readP90Ms"] = xs[xs.size * 9 / 10]
                p.extra["readMaxMs"] = xs.last()
                p.extra["readFailed"] = prof["read.failed"]?.size ?: 0
            }

            /** Bulk migration of [titles]: each searched by title and opened, 4 at a time, while [readerCount] users read. */
            suspend fun migrate(name: String, titles: List<Series>, readerCount: Int) {
                phases += measure(name, providers, stores) { p ->
                    val gate = Semaphore(4)
                    var matched = 0
                    var correct = 0
                    val perTitle = mutableListOf<Long>()
                    val searchMs = mutableListOf<Long>()
                    val openMs = mutableListOf<Long>()
                    val migrationStart = testScheduler.currentTime
                    var done = false
                    // A fixed number of reads (the same chapters in every build), all made while the migration runs.
                    val reading = readers(readerCount, 8_000, titles.size / 25) { done }
                    val jobs = titles.map { sr ->
                        launch {
                            gate.withPermit {
                                val t0 = testScheduler.currentTime
                                val card = agg.search(sr.title, s).firstOrNull { it.title.equals(sr.title, ignoreCase = true) }
                                searchMs += testScheduler.currentTime - t0
                                if (card != null) {
                                    matched++
                                    val t1 = testScheduler.currentTime
                                    val update = agg.update(card.key, null, fetchDetails = true, fetchChapters = true, s)
                                    openMs += testScheduler.currentTime - t1
                                    val e = HostEntry(card.key, sr.title, null, emptyList())
                                    record(e, update)
                                    host[sr.index] = e
                                    val linked = update.state.bindings.filterValues { !it.unverified }
                                    if (linked.isNotEmpty() && linked.all { (sid, b) -> sid in sr.carriers && b.series.id == "w${sr.index}" }) correct++
                                }
                                perTitle += testScheduler.currentTime - t0
                            }
                        }
                    }
                    jobs.forEach { it.join() }
                    done = true
                    reading.forEach { it.join() }
                    p.extra["migrationMs"] = testScheduler.currentTime - migrationStart
                    // The app stays open a few minutes after a migration, as after an update (see LINGER_MS).
                    delay(LINGER_MS)
                    p.extra["titles"] = titles.size
                    p.extra["matched"] = matched
                    p.extra["correctLinks"] = correct
                    p.extra["medianPerTitleMs"] = perTitle.sorted()[perTitle.size / 2]
                    p.extra["meanPerTitleMs"] = perTitle.sum() / perTitle.size
                    p.extra["p90PerTitleMs"] = perTitle.sorted()[perTitle.size * 9 / 10]
                    p.extra["medianSearchMs"] = searchMs.sorted()[searchMs.size / 2]
                    p.extra["p90SearchMs"] = searchMs.sorted()[searchMs.size * 9 / 10]
                    p.extra["medianOpenMs"] = openMs.sorted()[openMs.size / 2]
                    p.extra["p90OpenMs"] = openMs.sorted()[openMs.size * 9 / 10]
                    readStats(p)
                }
            }

            // 1. Bulk migration (cold caches): every series searched by title and opened, 4 at a time, 2 users reading.
            migrate("migration", world.series, readerCount = 2)

            /** One host library update of every entry, one at a time; optional concurrent reading. */
            suspend fun refresh(name: String, hours: Long, readerCount: Int = 0, outage: String? = null, workers: Int = 1) {
                offset += hours * HOUR
                outage?.let { byId.getValue(it).down = true }
                phases += measure(name, providers, stores) { p ->
                    var done = false
                    val reading = readers(readerCount, 4_000, 12) { done }
                    val refreshStart = testScheduler.currentTime
                    var lost = 0
                    var withheld = 0
                    var missingFresh = 0
                    var missingLinked = 0
                    var missingLinked12h = 0
                    var maxMissAge = 0L
                    var missingWrong = 0
                    var completeChapters = 0L
                    var truthChapters = 0L
                    val newDelays = java.util.Collections.synchronizedList(mutableListOf<Long>())
                    val gate = Semaphore(workers)
                    val updates = world.series.map { sr -> launch { gate.withPermit {
                        val e = host[sr.index] ?: return@withPermit
                        val before = chapterNumbers(e)
                        val at = now()
                        val passed = if (HOST_CHAPTERS) e.chapters else emptyList()
                        // A failed entry update leaves the host's chapters as they are (a withheld list, see ChaptersWithheldException).
                        val update = try { agg.update(e.key, e.memo.takeIf { HOST_MEMO }, fetchDetails = false, fetchChapters = true, s, Refresh.EXPLICIT, titleHint = e.title,
                            recovered = passed.flatMap { it.releases }.groupBy { it.sourceId }.mapValues { (_, rs) -> rs.first().seriesId },
                            hostChapters = passed.map { alexandria.core.HostChapter(it.url, null, it.releases) }) } catch (x: ChaptersWithheldException) { withheld++; null }
                        if (update != null) record(e, update)
                        val after = chapterNumbers(e)
                        val truth = sr.truth(at)
                        lost += (before intersect truth).count { it !in after }
                        // Chapters that were already out for over an hour somewhere but are not listed yet.
                        val miss = sr.truth(at - HOUR).filter { it !in after }
                        missingFresh += miss.size
                        val wrongLink = (update?.state ?: e.memo!!).bindings.values.any { !it.unverified && it.series.id != "w${sr.index}" }
                        if (wrongLink) missingWrong += miss.size
                        // Out for over an hour on a provider this series is linked to, yet not listed: a refresh miss.
                        val linked = (update?.state ?: e.memo!!).bindings.filterValues { !it.unverified }.keys.filter { it in sr.carriers }
                        for (n in 1..sr.releases.size) {
                            if (n in after) continue
                            val seen = sr.firstSeen(n, linked) ?: continue
                            val age = at - seen
                            if (age > HOUR) missingLinked++
                            if (age > 12 * HOUR) missingLinked12h++
                            if (age > HOUR) maxMissAge = maxOf(maxMissAge, age)
                        }
                        // New in the host's list now: how long after its first appearance on a linked provider.
                        (after - before).forEach { n -> sr.firstSeen(n, linked)?.let { if (it > start) newDelays += at - it } }
                        if (miss.isNotEmpty() && System.getenv("LOA_SCALE_DEBUG") == "1" && missingFresh < 40) {
                            println("DEBUG ${sr.index} ${sr.title} carriers=${sr.carriers} lag=${sr.lag} gaps=${sr.gaps} missing=$miss of ${sr.releases.size} " +
                                "bindings=${update?.state?.bindings?.mapValues { it.value.series.id + (if (it.value.unverified) "?" else "") }} spares=${update?.state?.spares?.keys} misses=${update?.state?.misses?.keys} unavailable=${update?.unavailableSources} key=${e.key.value}")
                        }
                        completeChapters += truth.count { it in after }
                        truthChapters += truth.size
                    } } }
                    updates.forEach { it.join() }
                    val refreshMs = testScheduler.currentTime - refreshStart
                    done = true
                    reading.forEach { it.join() }
                    // The process lingers a few minutes after a library update (background work may finish; its
                    // requests count in this phase, its time is not part of refreshMs).
                    delay(LINGER_MS)
                    p.extra["refreshMs"] = refreshMs
                    p.extra["perSeriesMs"] = refreshMs / host.size.coerceAtLeast(1)
                    p.extra["lostChapters"] = lost
                    p.extra["withheld"] = withheld
                    p.extra["missingOlderThan1h"] = missingFresh
                    p.extra["missingOnLinked"] = missingLinked
                    p.extra["missingOnLinkedOver12h"] = missingLinked12h
                    p.extra["maxMissAgeH"] = "%.1f".format(maxMissAge / HOUR.toDouble())
                    p.extra["missingOnWrongLinks"] = missingWrong
                    newDelays.sort()
                    p.extra["newChapters"] = newDelays.size
                    if (newDelays.isNotEmpty()) {
                        p.extra["newDelayMedianH"] = "%.1f".format(newDelays[newDelays.size / 2] / HOUR.toDouble())
                        p.extra["newDelayMaxH"] = "%.1f".format(newDelays.last() / HOUR.toDouble())
                    }
                    // Coverage: linked providers per series, and how many carriers are linked.
                    val linkedCounts = world.series.mapNotNull { sr -> host[sr.index]?.memo?.bindings?.count { !it.value.unverified } }
                    p.extra["avgLinked"] = "%.2f".format(linkedCounts.average())
                    p.extra["carriersLinked"] = world.series.sumOf { sr -> host[sr.index]?.memo?.bindings?.count { (sid, b) -> !b.unverified && sid in sr.carriers } ?: 0 }
                    p.extra["freshestLinked"] = world.series.count { sr ->
                        val first = sr.carriers.minByOrNull { sr.lag.getValue(it) }
                        host[sr.index]?.memo?.bindings?.get(first)?.unverified == false
                    }
                    p.extra["completeness"] = "%.4f".format(completeChapters.toDouble() / truthChapters)
                    readStats(p)
                }
                outage?.let { byId.getValue(it).down = false }
            }

            /** Reading with nothing else running: the baseline the reads during bulk work are compared with. */
            suspend fun idleReads(name: String) {
                phases += measure(name, providers, stores) { p ->
                    readers(4, 5_000, 15) { false }.forEach { it.join() }
                    readStats(p)
                }
            }

            refresh("refresh+6h", 6)
            idleReads("reads-idle")
            refresh("refresh+24h", 18, readerCount = 4)
            refresh("refresh+36h", 12)
            refresh("refresh+48h", 12)
            refresh("refresh+72h-outage", 24, outage = "beta")
            refresh("refresh+96h", 24)
            refresh("refresh+120h", 24)

            // 2. Warm persisted caches: the app restarts (in-memory caches gone), the user reads, re-migrates a quarter
            //    of the library (re-adding entries from search), and the next library update runs.
            boot().let { (a, c, l) -> agg = a; cache = c; lists = l }
            idleReads("reads-after-restart")
            migrate("migration-warm", world.series.filterIndexed { i, _ -> i % 4 == 1 }, readerCount = 2)
            refresh("refresh+144h-warm", 24, readerCount = 4)
            // 3. Stress: a host that updates 4 entries at a time while 4 users read (bulk and interactive work compete).
            refresh("refresh+168h-parallel", 24, readerCount = 4, workers = 4)

            val heap = usedHeapMb() - heap0
            // Measured objects must still be reachable when the heap is read (else the JIT lets the GC take them).
            java.lang.ref.Reference.reachabilityFence(agg)
            java.lang.ref.Reference.reachabilityFence(host)
            java.lang.ref.Reference.reachabilityFence(cache)
            java.lang.ref.Reference.reachabilityFence(lists)
            out = buildString {
                append("{\"size\":").append(n).append(",\"heapMb\":").append(heap)
                append(",\"storeChars\":").append(store.chars() + listStore.chars())
                append(",\"storePuts\":").append(store.puts.get() + listStore.puts.get())
                append(",\"storeRewrittenChars\":").append(store.rewrittenChars.get() + listStore.rewrittenChars.get())
                append(",\"phases\":[").append(phases.joinToString(",") { it.json() }).append("]}")
            }
            println("size $n done: $out")
            notes.entries.sortedByDescending { it.value.size }.take(25).forEach { (k, v) -> println("NOTE ${v.size}x $k" + if (v.any { it > 0 }) " median ${v.sorted()[v.size / 2]} max ${v.max()}" else "") }
            notes.clear()
        }
        return out
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        val FEED_PROVIDERS = setOf("alpha", "delta", "zeta")
        const val FEED_PAGE = 40
        const val LINGER_MS = 5 * 60_000L
        val REGULAR = System.getenv("LOA_SCALE_REGULAR") == "1"

        /**
         * What the simulated host gives back (LOA_SCALE_HOST): `full` (Mihon: the manga memo, the entry's chapters
         * with their memos), `nomemo` (no manga memo), `nochapters` (no chapters passed to getMangaUpdate, no chapter
         * memos), `bare` (neither). Tachimanga's behaviour here is unknown.
         */
        private val HOST = System.getenv("LOA_SCALE_HOST")?.takeIf { it.isNotBlank() } ?: "full"
        val HOST_MEMO = HOST == "full" || HOST == "nochapters"
        val HOST_CHAPTERS = HOST == "full" || HOST == "nomemo"
    }
}
