package alexandria.core.refresh

import alexandria.core.sources.SourceAdapter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** One entry of a provider's "recently updated" feed: a series and when it last gained a chapter (provider time). */
data class FeedEntry(val seriesId: String, val updatedAt: Long)

/** One page of a provider's update feed, newest first. */
data class FeedPage(val entries: List<FeedEntry>, val hasMore: Boolean)

/**
 * Shared provider update feeds: one request tells which of many series gained a chapter, so a library update does
 * not have to fetch every chapter list to find the few that changed.
 *
 * A provider's feed is read newest first and extended page by page only as far back as some series needs (its last
 * check), at most [MAX_PAGES] pages; a window is reused for [WINDOW_TTL_MS]. For a series last checked at `t` the
 * answer is:
 *  - **changed** when the feed lists it with an update after `t - SLACK_MS` (provider clocks and indexing lag are not
 *    ours, so the margin errs towards asking);
 *  - **unchanged** only when the feed reaches back past `t - SLACK_MS` (or ends) without listing such an update;
 *  - **unknown** (null) when the feed cannot be read or does not reach back far enough: the caller falls back to its
 *    interval policy. Nothing is ever skipped on a guess.
 */
class UpdateFeeds(private val clock: () -> Long, private val fetch: suspend (SourceAdapter, Int) -> FeedPage?) {

    private class Window(val readAt: Long) {
        val pages = mutableListOf<FeedPage>()
        val latest = HashMap<String, Long>()
        var failed = false
        val oldest: Long get() = pages.lastOrNull()?.entries?.minOfOrNull { it.updatedAt } ?: Long.MAX_VALUE
        val ended: Boolean get() = pages.lastOrNull()?.hasMore == false
        fun add(p: FeedPage) {
            pages += p
            p.entries.forEach { e -> latest.merge(e.seriesId, e.updatedAt, ::maxOf) }
        }
    }

    private val windows = ConcurrentHashMap<String, Window>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Requests made to feeds (for diagnostics and benchmarks). */
    @Volatile var requests = 0L
        private set

    /** The verdict for [seriesId] on [adapter] last checked at [since], and the time the feed was read (the new check time). */
    suspend fun changedSince(adapter: SourceAdapter, seriesId: String, since: Long): Pair<Boolean, Long>? {
        val lock = locks.getOrPut(adapter.id) { Mutex() }
        return lock.withLock {
            val now = clock()
            var w = windows[adapter.id]?.takeIf { now - it.readAt < WINDOW_TTL_MS }
            if (w == null) {
                w = Window(now)
                windows[adapter.id] = w
            }
            val horizon = since - SLACK_MS
            while (!w.failed && !w.ended && w.oldest > horizon && w.pages.size < MAX_PAGES) {
                requests++
                val page = runCatching { fetch(adapter, w.pages.size + 1) }.getOrNull()
                if (page == null) {
                    w.failed = true
                } else {
                    w.add(page)
                    if (page.entries.isEmpty()) break
                }
            }
            val updated = (w.latest[seriesId] ?: Long.MIN_VALUE) > horizon
            when {
                updated -> true to w.readAt
                w.pages.isNotEmpty() && (w.oldest <= horizon || w.ended) -> false to w.readAt
                else -> null
            }
        }
    }

    fun clear() = windows.clear()

    companion object {
        const val MAX_PAGES = 10
        const val WINDOW_TTL_MS = 15 * RefreshPolicy.MINUTE
        const val SLACK_MS = 2 * RefreshPolicy.HOUR
    }
}
