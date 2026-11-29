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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Live latency benchmark: what the user waits for (each search, opening each series, opening a chapter, its first
 * images, a library update) on a fresh install, plus every HTTP request (host, duration, outcome). Opt-in:
 * `LOA_BENCH=1 LOA_BENCH_OUT=<file> ./gradlew :core:test --tests '*LatencyBenchmark*'`.
 */
class LatencyBenchmark {
    private class Req(val host: String, val path: String, val ms: Long, val outcome: String, val bytes: Long, val at: Long)

    private val t0 = System.currentTimeMillis()
    private val reqs = java.util.Collections.synchronizedList(mutableListOf<Req>())
    private val logs = java.util.Collections.synchronizedList(mutableListOf<String>())

    private val tracer = Interceptor { chain ->
        val r = chain.request()
        val start = System.currentTimeMillis()
        try {
            chain.proceed(r).also { resp ->
                reqs += Req(r.url.host, r.url.encodedPath.take(60), System.currentTimeMillis() - start, resp.code.toString(), resp.body.contentLength(), start - t0)
            }
        } catch (e: java.io.IOException) {
            reqs += Req(r.url.host, r.url.encodedPath.take(60), System.currentTimeMillis() - start, e::class.simpleName ?: "IOException", -1, start - t0)
            throw e
        }
    }

    @Test
    fun `live latency profile`(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue("set LOA_BENCH=1", System.getenv("LOA_BENCH") == "1")
        var settings = AggregatorSettings()
        val store = InMemoryStore()
        val cache = CacheManager(store)
        val health = ProviderHealth(store)
        lateinit var agg: Aggregator
        val jar = object : okhttp3.CookieJar {
            private val all = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Cookie>()
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) { all += cookies }
            override fun loadForRequest(url: okhttp3.HttpUrl) = all.filter { it.matches(url) }
        }
        // Mihon's network client: 30 s connect / read / write timeouts.
        val conn = object : okhttp3.EventListener() {
            val starts = java.util.concurrent.ConcurrentHashMap<okhttp3.Call, Long>()
            override fun connectStart(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) { starts[call] = System.currentTimeMillis() }
            override fun connectEnd(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: okhttp3.Protocol?) {
                starts.remove(call)?.let { val ms = System.currentTimeMillis() - it; if (ms > 300) logs += "CONNECT ${call.request().url.host} ${ms}ms" }
            }
            override fun connectFailed(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: okhttp3.Protocol?, ioe: java.io.IOException) {
                logs += "CONNECT FAILED ${call.request().url.host} ${(starts.remove(call)?.let { System.currentTimeMillis() - it })}ms ${ioe.message}"
            }
            override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) { logs += "CALL FAILED ${call.request().url.host} ${ioe::class.simpleName} ${ioe.message}" }
            val marks = java.util.concurrent.ConcurrentHashMap<okhttp3.Call, MutableList<Pair<String, Long>>>()
            fun mark(call: okhttp3.Call, what: String) { marks.getOrPut(call) { java.util.Collections.synchronizedList(mutableListOf()) } += what to System.currentTimeMillis() }
            override fun callStart(call: okhttp3.Call) = mark(call, "start")
            override fun dnsStart(call: okhttp3.Call, domainName: String) = mark(call, "dns")
            override fun dnsEnd(call: okhttp3.Call, domainName: String, inetAddressList: List<java.net.InetAddress>) = mark(call, "dnsEnd(${inetAddressList.size})")
            override fun connectionAcquired(call: okhttp3.Call, connection: okhttp3.Connection) = mark(call, "conn")
            override fun requestHeadersStart(call: okhttp3.Call) = mark(call, "send")
            override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) = mark(call, "headers")
            override fun callEnd(call: okhttp3.Call) {
                mark(call, "end")
                val m = marks.remove(call) ?: return
                val t0 = m.first().second
                if (m.last().second - t0 > 2_000) logs += "SLOWCALL ${call.request().url.host}${call.request().url.encodedPath.take(40)} " + m.joinToString(" ") { "${it.first}+${it.second - t0}" }
            }
        }
        val client = OkHttpClient.Builder().cookieJar(jar).eventListener(conn)
            .connectTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(FallbackInterceptor({ agg.reader }, { settings }))
            .addNetworkInterceptor(tracer)
            .build()
        val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true; explicitNulls = false }
        val ua = "LibraryOfAlexandria/bench"
        val registry = SourceRegistry.defaults(AdapterContext(client, json, ua), health)
        // A fresh install of the extension: every source, the 18+ ones hidden (LOA_BENCH_ADULT=1 shows them).
        if (System.getenv("LOA_BENCH_ADULT") != "1") {
            val ids = registry.all.map { it.id }
            settings = settings.copy(enabledSources = alexandria.core.config.SourcePolicy.effective(emptySet(), ids, alexandria.core.config.SourcePolicy.hidden(false)))
        }
        val meta = MetadataResolver(MangaBakaClient(client, json, ua), AniListClient(client, json, ua), cache, log = { logs += it })
        agg = Aggregator(registry, meta, cache, client, log = { logs += "${System.currentTimeMillis() - t0}ms $it" })

        val timings = linkedMapOf<String, MutableList<Pair<String, Long>>>()
        val failures = mutableListOf<String>()
        suspend fun <T> timed(group: String, what: String, block: suspend () -> T): T? {
            val t = System.currentTimeMillis()
            return try { block() } catch (e: Exception) { failures += "$group $what: ${e::class.simpleName}: ${e.message}"; null }
                .also { synchronized(timings) { timings.getOrPut(group) { mutableListOf() } += what to (System.currentTimeMillis() - t) } }
        }

        val queries = (System.getenv("LOA_BENCH_QUERIES")?.split(',')) ?: listOf(
            "solo leveling", "one piece", "omniscient reader's viewpoint", "chainsaw man", "the beginning after the end",
            "frieren", "blue lock", "kagurabachi", "nano machine", "tower of god",
        )
        // A user looks at results before tapping one: rate limiters refill meanwhile, as they do in real use.
        val pause = System.getenv("LOA_BENCH_PAUSE_MS")?.toLongOrNull() ?: 3_000L
        val opened = mutableListOf<Pair<String, SeriesKey>>()
        for (q in queries) {
            kotlinx.coroutines.delay(pause)
            val cards = timed("search", q) { agg.search(q, settings) }.orEmpty()
            if (cards.isEmpty()) failures += "search $q: no results"
            cards.firstOrNull()?.let { opened += q to it.key }
        }
        val states = mutableMapOf<String, SeriesState>()
        val chapters = mutableMapOf<String, List<ChapterEntry>>()
        for ((q, k) in opened) {
            kotlinx.coroutines.delay(pause)
            timed("open", q) { agg.update(k, null, fetchDetails = true, fetchChapters = true, settings = settings) }?.let { u ->
                states[k.value] = u.state
                chapters[k.value] = u.chapters.orEmpty()
                if (u.chapters.isNullOrEmpty()) failures += "open $q: no chapters"
            }
        }
        for ((q, k) in opened.take(6)) {
            val c = chapters[k.value]?.firstOrNull() ?: continue
            kotlinx.coroutines.delay(pause)
            val res = timed("chapter", q) { agg.pages(c.url, c.releases, settings) } ?: continue
            timed("first 3 images", q) {
                res.pages.take(3).map { p ->
                    async {
                        val url = if (p.lazy) agg.resolveImage(p.imageUrl, settings) else p.imageUrl
                        val src = FallbackInterceptor.pageToken(url)?.sourceId
                        val headers = src?.let { registry[it] }?.imageHeaders(FallbackInterceptor.stripTag(url)).orEmpty()
                        val req = Request.Builder().url(url).apply { headers.forEach { (a, b) -> header(a, b) } }.build()
                        val t = System.currentTimeMillis()
                        withContext(Dispatchers.IO) { client.newCall(req).execute().use { r -> if (!r.isSuccessful) error("HTTP ${r.code}"); r.body.bytes().size.also {
                            logs += "IMAGE $q ${res.chosen.sourceId} ${req.url.host} -> ${r.request.url.host} ${System.currentTimeMillis() - t}ms ${it}B"
                        } } }
                    }
                }.awaitAll()
            }
        }
        // Reopening (warm): what a second visit costs.
        for ((q, k) in opened.take(4)) timed("reopen", q) { agg.update(k, states[k.value], fetchDetails = true, fetchChapters = true, settings = settings) }
        // Library update right away (lists fresh) is cheap; force a real one by asking with an empty memo... use the stored state.
        val gate = Semaphore(4)
        timed("library update (all, 4 at once)", "total") {
            opened.map { (q, k) -> async { gate.withPermit { timed("library update item", q) { agg.update(k, states[k.value], fetchDetails = false, fetchChapters = true, settings = settings) } } } }.awaitAll()
        }

        val out = buildString {
            for ((group, list) in timings) {
                val ms = list.map { it.second }.sorted()
                appendLine("%-34s n=%2d  median %6d  p90 %6d  max %6d  total %7d".format(group, ms.size, ms[ms.size / 2], ms[(ms.size * 9 / 10).coerceAtMost(ms.size - 1)], ms.last(), ms.sum()))
                list.forEach { (w, t) -> appendLine("      %-36s %6d".format(w, t)) }
            }
            appendLine("failures: ${failures.size}"); failures.forEach { appendLine("  - $it") }
            val all = reqs.toList()
            appendLine("requests: ${all.size}; errors: ${all.count { !it.outcome.startsWith("2") && !it.outcome.startsWith("3") }}")
            appendLine("per host: n  median  p90  max  errors")
            all.groupBy { it.host }.entries.sortedByDescending { it.value.size }.forEach { (h, l) ->
                val ms = l.map { it.ms }.sorted()
                appendLine("  %-32s %4d %6d %6d %6d %4d %s".format(h, l.size, ms[ms.size / 2], ms[(ms.size * 9 / 10).coerceAtMost(ms.size - 1)], ms.last(),
                    l.count { !it.outcome.startsWith("2") && !it.outcome.startsWith("3") }, l.map { it.outcome }.filter { !it.startsWith("2") }.groupingBy { it }.eachCount()))
            }
            appendLine("slowest requests:")
            all.sortedByDescending { it.ms }.take(25).forEach { appendLine("  %6d ms @%6d %s %s%s %s".format(it.ms, it.at, it.outcome, it.host, it.path, if (it.bytes >= 0) "${it.bytes}B" else "")) }
            appendLine("log lines (failed / timeout / slow):")
            logs.filter { "failed" in it || "did not answer" in it || "timing" in it || "IMAGE" in it || "CONNECT" in it || "SLOWCALL" in it || it.contains(" chapter ") || it.startsWith("chapter") || "CALL FAILED" in it || "not waiting" in it || "not linking" in it || "kept as spares" in it }.take(400).forEach { appendLine("  $it") }
        }
        println(out)
        System.getenv("LOA_BENCH_OUT")?.takeIf { it.isNotBlank() }?.let { File(it).writeText(out) }
    }
}
