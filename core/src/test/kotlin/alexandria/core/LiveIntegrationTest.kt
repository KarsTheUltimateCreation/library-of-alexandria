package alexandria.core

import alexandria.core.cache.CacheManager
import alexandria.core.cache.InMemoryStore
import alexandria.core.config.AggregatorSettings
import alexandria.core.fallback.FallbackInterceptor
import alexandria.core.metadata.AniListClient
import alexandria.core.metadata.MangaBakaClient
import alexandria.core.metadata.MetadataResolver
import alexandria.core.ranking.ProviderHealth
import alexandria.core.sources.AdapterContext
import alexandria.core.sources.SourceRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Hits the real services. Opt-in: `LOA_LIVE=1 ./gradlew :core:test --tests '*LiveIntegrationTest*'`.
 * Results depend on third-party sites and may change over time.
 */
class LiveIntegrationTest {
    private fun live() = assumeTrue("set LOA_LIVE=1 to run live tests", System.getenv("LOA_LIVE") == "1")

    private val settings = AggregatorSettings(languages = listOf("en"), requestTimeoutSeconds = 30)
    private val logs = mutableListOf<String>()

    private fun aggregator(): Aggregator {
        val store = InMemoryStore()
        val cache = CacheManager(store)
        val health = ProviderHealth(store)
        lateinit var agg: Aggregator
        // Host apps always give extensions a cookie jar; some providers (Hiperdex) need the session cookie.
        val jar = object : okhttp3.CookieJar {
            private val all = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Cookie>()
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) { all += cookies }
            override fun loadForRequest(url: okhttp3.HttpUrl) = all.filter { it.matches(url) }
        }
        val client = OkHttpClient.Builder().cookieJar(jar)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(FallbackInterceptor({ agg.reader }, { settings }))
            .build()
        val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }
        val ua = "LibraryOfAlexandria/1.0-test (+https://github.com/KarsTheUltimateCreation/library-of-alexandria)"
        val ctx = AdapterContext(client, json, ua)
        val registry = SourceRegistry.defaults(ctx, health)
        val log: (String) -> Unit = { synchronized(logs) { logs += it }; println("  [log] $it") }
        val meta = MetadataResolver(MangaBakaClient(client, json, ua), AniListClient(client, json, ua), cache, log = log)
        agg = Aggregator(registry, meta, cache, client, log = log)
        return agg
    }

    @Test
    fun `update feeds and latest titles from the live sites`() = runBlocking {
        live()
        val agg = aggregator()
        val now = System.currentTimeMillis()
        for (id in listOf("mangapill", "mangadex")) {
            val adapter = agg.registry[id]!!
            val page = adapter.updates(1)
            println("$id feed: ${page?.entries?.size} entries, newest ${page?.entries?.maxOfOrNull { it.updatedAt }?.let { (now - it) / 60_000 }} min ago, " +
                "oldest ${page?.entries?.minOfOrNull { it.updatedAt }?.let { (now - it) / 3_600_000 }} h ago")
            assertTrue(page != null && page.entries.size >= 20, "$id: feed entries")
            assertTrue(page.entries.all { it.updatedAt in now - 30L * 86_400_000..now + 3_600_000 }, "$id: plausible times")
            assertTrue(page.entries.all { it.seriesId.isNotBlank() })
        }
        // The feed's ids are the adapter's series ids: one of them opens.
        val pill = agg.registry["mangapill"]!!
        val first = pill.updates(1)!!.entries.first()
        val chapters = pill.chapters(alexandria.core.model.SourceSeries("mangapill", first.seriesId, ""), listOf("en"))
        assertTrue(chapters.isNotEmpty(), "feed id ${first.seriesId} lists chapters")
        // Latest shows series titles, not chapter numbers.
        val latest = pill.latest(1)
        println("mangapill latest: ${latest.take(5).map { it.title }}")
        assertTrue(latest.size >= 20 && latest.none { Regex("""^#\s*\d""").containsMatchIn(it.title) }, latest.take(10).map { it.title }.toString())
    }

    @Test
    fun `a library update right after opening reuses every list and leaves the host's chapters alone`() = runBlocking {
        live()
        val agg = aggregator()
        val card = agg.search("one punch man", settings).first { it.title.contains("One", ignoreCase = true) }
        val opened = agg.update(card.key, null, true, true, settings)
        val list = opened.chapters!!
        println("opened ${card.title}: ${list.size} chapters, sources ${opened.state.bindings.keys}, marks ${opened.state.lists.keys}")
        assertTrue(list.size > 50)
        assertEquals(opened.state.bindings.filterValues { !it.unverified }.keys, opened.state.lists.keys, "every linked list is marked")
        val host = list.map { HostChapter(it.url, it.name, it.releases.take(3)) }
        val t0 = System.currentTimeMillis()
        val again = agg.update(card.key, opened.state, false, true, settings, hostChapters = host)
        val ms = System.currentTimeMillis() - t0
        println("library update: ${ms} ms, chapters returned: ${again.chapters?.size}")
        assertTrue(again.chapters == null, "unchanged: the host keeps its rows")
        assertTrue(ms < 5_000, "no list refetched ($ms ms)")
    }

    @Test
    fun `adapters search and list chapters`() = runBlocking {
        live()
        val agg = aggregator()
        // mgeko carries mostly manhwa/manhua (no One Piece).
        val queries = mapOf("mgeko" to "Omniscient Reader's Viewpoint", "loa_asurascans" to "Overgeared", "loa_mangatown" to "Berserk", "loa_flamecomics" to "Omniscient Reader",
            // Most of Manga Ball's library is on its Cloudflare-challenged mirror (not listed); this series has readable chapters.
            "loa_mangaball" to "Solo Leveling")
        // Adult and gallery providers do not carry these series (and two sit behind Cloudflare challenges); they are
        // exercised through the unified-series tests instead.
        for (adapter in agg.registry.all.filter { !it.adult && it.role == alexandria.core.sources.ProviderRole.SERIES }) {
            val query = queries[adapter.id] ?: "One Piece"
            val hits = adapter.search(query)
            println("${adapter.id}: ${hits.size} hits -> ${hits.take(3).map { it.title + " [" + it.id + "]" }}")
            assertTrue(hits.isNotEmpty(), "${adapter.id} search returned nothing")
            val target = hits.firstOrNull { it.title.equals(query, true) } ?: hits.first { it.title.contains(query.substringBefore('\''), true) }
            val detailed = adapter.details(target)
            println("  details: alt=${detailed.altTitles.take(4)} ids=${detailed.ids} kind=${detailed.kind} status=${detailed.status}")
            val chapters = adapter.chapters(detailed, listOf("en"))
            println("  chapters: ${chapters.size}, first=${chapters.lastOrNull()?.label}, last=${chapters.firstOrNull()?.label}")
            // MangaDex and Manga Ball list only part of a series (licensing; Manga Ball's directly readable mirror).
            if (adapter.id != "mangadex" && adapter.id != "loa_mangaball") assertTrue(chapters.size > 100, "${adapter.id} chapter list too small")
            // Some listed chapters are broken upstream (MangaDex lists chapters whose at-home lookup 404s),
            // so try a few; the aggregator itself handles this through fallback.
            val pool = if (chapters.size > 1) chapters.filter { !it.externalOnly } else {
                val latest = adapter.latest(1).first()
                adapter.chapters(adapter.details(latest), listOf("en")).also { println("  (using latest: ${latest.title}, ${it.size} ch)") }
            }
            val pages = pool.take(4).firstNotNullOfOrNull { c ->
                runCatching { adapter.pages(c, dataSaver = false) }.onFailure { println("  pages failed for '${c.label}': ${it.message}") }
                    .getOrNull()?.takeIf { it.isNotEmpty() }?.also { println("  pages for '${c.label}': ${it.size} e.g. ${it.first().imageUrl}") }
            }
            assertTrue(!pages.isNullOrEmpty(), "${adapter.id} returned no pages for 4 chapters")
        }
    }

    @Test
    fun `end to end unified series`() = runBlocking {
        live()
        val agg = aggregator()
        val cards = agg.search("Solo Leveling", settings)
        println("search: " + cards.take(8).joinToString { "${it.title} <${it.key}>" })
        val card = cards.first { it.title.equals("Solo Leveling", true) }
        // Default settings are provider-only: the series is identified by a provider entry, not a catalogue id.
        if (settings.externalMetadata) assertTrue(card.key is SeriesKey.MangaBaka, "expected MangaBaka identity, got ${card.key}")
        else assertTrue(card.key is SeriesKey.Provider, "expected a provider identity, got ${card.key}")

        val update = agg.update(card.key, null, fetchDetails = true, fetchChapters = true, settings)
        println("bindings: " + update.state.bindings.map { (k, v) -> "$k=${v.series.title} (${"%.2f".format(v.confidence)}: ${v.reason})" })
        println("cover: ${update.details.coverUrl?.substringBefore('#')}")
        println("chapters: ${update.chapters?.size}; newest=${update.chapters?.firstOrNull()?.name} oldest=${update.chapters?.lastOrNull()?.name}")
        println("description tail:\n" + update.details.description?.substringAfter("— Library of Alexandria —"))
        assertTrue((update.chapters?.size ?: 0) >= 150)
        assertTrue(update.state.bindings.keys.containsAll(listOf("weebcentral")), "weebcentral should be linked")
        assertTrue(update.state.bindings.size >= 2, "corroborated links to several providers without any metadata service")
        assertTrue(update.state.bindings.values.none { it.series.title.contains("novel", true) || it.series.title.contains("ragnarok", true) })

        val chapter = update.chapters!!.first { it.name.startsWith("Chapter 100") }
        val res = agg.pages(chapter.url, chapter.releases, settings)
        println("chapter 100 -> ${res.chosen.sourceId}, ${res.pages.size} pages, notes=${res.notes}, fallbacks=${res.fallbacks.map { it.sourceId }}")
        assertTrue(res.pages.size > 5)

        // Image download through the client exercises the interceptor path.
        val client = OkHttpClient.Builder().addInterceptor(FallbackInterceptor({ agg.reader }, { settings })).build()
        val p = res.pages.first()
        client.newCall(Request.Builder().url(p.imageUrl).apply { p.headers.forEach { (k, v) -> header(k, v) } }.build()).execute().use {
            println("first image: HTTP ${it.code} ${it.header("Content-Type")} ${it.body.contentLength()} bytes")
            assertTrue(it.isSuccessful)
        }

        // Memo-less hosts: resolution must still work from persisted bindings alone.
        val res2 = agg.pages(chapter.url, null, settings)
        assertTrue(res2.pages.isNotEmpty())
    }

    @Test
    fun `per chapter quality comparison across providers`() = runBlocking {
        live()
        val agg = aggregator()
        val card = agg.search("Berserk", settings).first { it.title.equals("Berserk", true) }
        val update = agg.update(card.key, null, fetchDetails = true, fetchChapters = true, settings)
        println("bindings: " + update.state.bindings.map { (k, v) -> "$k=${v.series.title}" })
        val multi = update.chapters!!.filter { c -> c.releases.map { it.sourceId }.distinct().size >= 2 }
        println("chapters: ${update.chapters.size}, with 2+ providers: ${multi.size}")
        println("report: " + update.report?.summaryLines())
        assertTrue(multi.isNotEmpty(), "expected overlapping providers for Berserk")
        val target = multi[multi.size / 2]
        for (mode in alexandria.core.config.QualityMode.entries) {
            val s = settings.copy(qualityMode = mode)
            agg.cache.clear("choice:")
            val res = agg.pages(target.url, target.releases, s)
            println("${target.name} [$mode] -> ${res.chosen.sourceId} (${res.pages.size} pages) ${res.notes}")
            assertTrue(res.pages.isNotEmpty())
        }
    }

    @Test
    fun `provider-only entry and anilist fallback`() = runBlocking {
        live()
        val agg = aggregator()
        val noBaka = settings.copy(mangabaka = false)
        val cards = agg.search("Omniscient Reader", noBaka)
        println("anilist-only search: " + cards.take(5).joinToString { "${it.title} <${it.key}>" })
        assertTrue(cards.any { it.key is SeriesKey.AniList || it.key is SeriesKey.Provider })
        val noMeta = settings.copy(mangabaka = false, anilist = false)
        val provOnly = agg.search("Omniscient Reader", noMeta)
        println("provider-only search: " + provOnly.take(5).joinToString { "${it.title} <${it.key}>" })
        assertTrue(provOnly.all { it.key is SeriesKey.Provider })
    }

    @Test
    fun `1_6_6 providers resolve pages and download an image`() = runBlocking {
        live()
        val agg = aggregator()
        val client = OkHttpClient()
        for ((id, query) in listOf("loa_asurascans" to "Overgeared", "loa_mangatown" to "Berserk")) {
            val adapter = agg.registry[id]!!
            val hit = adapter.search(query).first { it.title.equals(query, true) }
            val chapters = adapter.chapters(adapter.details(hit), listOf("en"))
            val c = chapters[chapters.size / 2]
            val pages = adapter.pages(c, dataSaver = false)
            val first = pages.first().let { if (it.lazy) adapter.resolveImage(it.imageUrl) else it }
            val req = Request.Builder().url(first.imageUrl).apply { adapter.imageHeaders(first.imageUrl).forEach { (k, v) -> header(k, v) } }.build()
            val (code, type, bytes) = client.newCall(req).execute().use { Triple(it.code, it.header("Content-Type"), it.body.bytes().size) }
            println("$id: '${c.label}' n=${c.number} v=${c.volume} pages=${pages.size} lazy=${pages.first().lazy} image=$code $type ${bytes}B")
            assertTrue(code == 200 && bytes > 10_000 && type?.startsWith("image/") == true, "$id image download failed: $code $type")
        }
    }
}
