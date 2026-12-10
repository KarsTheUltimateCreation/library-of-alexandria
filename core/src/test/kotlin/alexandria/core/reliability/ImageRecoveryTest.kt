package alexandria.core.reliability

import alexandria.core.cache.CacheManager
import alexandria.core.cache.InMemoryStore
import alexandria.core.config.AggregatorSettings
import alexandria.core.fallback.FallbackInterceptor
import alexandria.core.fallback.ReaderResolver
import alexandria.core.model.ReaderPage
import alexandria.core.model.SourceChapter
import alexandria.core.model.SourceSeries
import alexandria.core.ranking.ChapterQualityAnalyzer
import alexandria.core.ranking.ProviderHealth
import alexandria.core.ranking.SourceRanker
import alexandria.core.sources.SourceAdapter
import alexandria.core.sources.SourceRegistry
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Image-level recovery when a page fails after its response headers arrived. */
class ImageRecoveryTest {
    private class ServerPages(override val id: String, private val server: MockWebServer, private val count: Int = 3) : SourceAdapter {
        override val name = id
        override val baseUrl = "https://$id.test"
        override val languages: Set<String>? = setOf("en")
        override suspend fun search(query: String) = emptyList<SourceSeries>()
        override suspend fun chapters(series: SourceSeries, languages: List<String>) = emptyList<SourceChapter>()
        override suspend fun pages(chapter: SourceChapter, dataSaver: Boolean) =
            (0 until count).map { ReaderPage(it, server.url("/$id/$it.jpg").toString()) }
        override fun seriesWebUrl(seriesId: String) = baseUrl
    }

    private fun setup(server: MockWebServer, fallback: Boolean = true, betaPages: Int = 3): Pair<OkHttpClient, String> {
        val store = InMemoryStore()
        val health = ProviderHealth(store)
        val ranker = SourceRanker(health)
        val registry = SourceRegistry(listOf(ServerPages("alpha", server), ServerPages("beta", server, betaPages)), health)
        val resolver = ReaderResolver(registry, ranker, ChapterQualityAnalyzer(ranker, health), CacheManager(store), OkHttpClient())
        val s = AggregatorSettings(qualityOptimization = false, sourceOrder = listOf("alpha", "beta"), sourceFallback = fallback)
        val ref = "mb:1|en:c:1"
        val res = runBlocking { resolver.resolve(ref, listOf(release("alpha"), release("beta")), s) }
        assertEquals("alpha", res.chosen.sourceId)
        val client = OkHttpClient.Builder().addInterceptor(FallbackInterceptor({ resolver }, { s })).build()
        return client to FallbackInterceptor.tagPage(res.pages[1].imageUrl, ref, 1, "alpha")
    }

    /** Serves fixed responses by path (alignment probes ask for neighbouring pages too); anything else is a 404. */
    private fun routes(server: MockWebServer, map: Map<String, () -> MockResponse>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                map[request.target]?.invoke() ?: MockResponse.Builder().code(404).build()
        }
    }

    /** The same neighbouring files on both releases (a re-hosted scan): evidence that page 1 is page 1 on both. */
    private fun sameNeighbours(): Map<String, () -> MockResponse> =
        listOf("/alpha/0.jpg", "/alpha/2.jpg", "/beta/0.jpg", "/beta/2.jpg").associateWith { p -> { png(800, 1200, p.substringAfterLast("/")) } }

    private fun png(w: Int, h: Int, tag: String = ""): MockResponse = MockResponse.Builder().code(200).addHeader("Content-Type", "image/png")
        .body(okio.Buffer().write(pngBytes(w, h)).writeUtf8(tag)).build()

    @Test
    fun `a page whose body is cut off is served from the next release`() {
        MockWebServer().use { server ->
            routes(
                server,
                mapOf(
                    "/alpha/1.jpg" to { MockResponse.Builder().code(200).addHeader("Content-Type", "image/jpeg").body("y".repeat(128 * 1024)).onResponseBody(SocketEffect.ShutdownConnection).build() },
                    "/beta/1.jpg" to { MockResponse.Builder().code(200).addHeader("Content-Type", "image/jpeg").body("BETA-PAGE-1").build() },
                ) + sameNeighbours(),
            )
            server.start()
            val (client, url) = setup(server)
            val body = client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
            assertEquals("BETA-PAGE-1", body)
        }
    }

    @Test
    fun `an html page served as an image is not handed to the reader`() {
        MockWebServer().use { server ->
            routes(
                server,
                mapOf(
                    "/alpha/1.jpg" to { MockResponse.Builder().code(200).addHeader("Content-Type", "application/octet-stream").body("<!DOCTYPE html><html>challenge</html>").build() },
                    "/beta/1.jpg" to { MockResponse.Builder().code(200).addHeader("Content-Type", "image/webp").body("BETA").build() },
                ) + sameNeighbours(),
            )
            server.start()
            val (client, url) = setup(server)
            assertEquals("BETA", client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() })
        }
    }

    @Test
    fun `a release with an extra credits page is aligned by page sizes`() {
        MockWebServer().use { server ->
            // alpha: 3 pages (portrait, failing spread, tall). beta: credits page first, then the same three.
            routes(
                server,
                mapOf(
                    "/alpha/0.jpg" to { png(800, 1200) }, "/alpha/1.jpg" to { MockResponse.Builder().code(500).build() }, "/alpha/2.jpg" to { png(800, 2000) },
                    "/beta/0.jpg" to { png(1000, 1000) }, "/beta/1.jpg" to { png(1000, 1500) }, "/beta/2.jpg" to { png(1600, 1200, "SPREAD") }, "/beta/3.jpg" to { png(1000, 2500) },
                ),
            )
            server.start()
            val (client, url) = setup(server, betaPages = 4)
            assertTrue(client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }.endsWith("SPREAD"))
        }
    }

    @Test
    fun `equal page counts with a different sequence are not substituted`() {
        MockWebServer().use { server ->
            // Same count, but beta's pages around position 1 do not match alpha's neighbours at any offset.
            routes(
                server,
                mapOf(
                    "/alpha/0.jpg" to { png(800, 1200) }, "/alpha/1.jpg" to { MockResponse.Builder().code(500).build() }, "/alpha/2.jpg" to { png(800, 2000) },
                    "/beta/0.jpg" to { png(1000, 1000) }, "/beta/1.jpg" to { png(1000, 1000, "WRONG") }, "/beta/2.jpg" to { png(1000, 1000) },
                ),
            )
            server.start()
            val (client, url) = setup(server)
            assertFailsWith<java.io.IOException> { client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() } }
        }
    }

    @Test
    fun `uniform page sizes are not substituted even when the counts match`() {
        MockWebServer().use { server ->
            routes(
                server,
                mapOf(
                    "/alpha/0.jpg" to { png(800, 1200) }, "/alpha/1.jpg" to { MockResponse.Builder().code(500).build() }, "/alpha/2.jpg" to { png(800, 1200) },
                    "/beta/0.jpg" to { png(1000, 1500) }, "/beta/1.jpg" to { png(1000, 1500, "SAME") }, "/beta/2.jpg" to { png(1000, 1500) },
                ),
            )
            server.start()
            val (client, url) = setup(server)
            // Equal counts and uniform sizes say nothing about order: the failed page stays failed.
            assertFailsWith<java.io.IOException> { client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() } }
        }
    }

    @Test
    fun `without fallback the body is streamed untouched`() {
        MockWebServer().use { server ->
            routes(server, mapOf("/alpha/1.jpg" to { MockResponse.Builder().code(200).addHeader("Content-Type", "image/jpeg").body("z".repeat(64 * 1024)).onResponseBody(SocketEffect.ShutdownConnection).build() }))
            server.start()
            val (client, url) = setup(server, fallback = false)
            assertFailsWith<java.io.IOException> { client.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() } }
            assertEquals(1, server.requestCount)
        }
    }
}

/** The first bytes of a PNG of the given size (signature + IHDR), enough for [alexandria.core.quality.ImageProbe]. */
internal fun pngBytes(w: Int, h: Int): ByteArray = ByteArray(64).also {
    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52).copyInto(it)
    for (i in 0 until 4) { it[16 + i] = (w shr (24 - 8 * i)).toByte(); it[20 + i] = (h shr (24 - 8 * i)).toByte() }
}
