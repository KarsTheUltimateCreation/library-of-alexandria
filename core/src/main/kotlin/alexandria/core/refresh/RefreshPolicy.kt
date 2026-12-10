package alexandria.core.refresh

import alexandria.core.model.PublicationStatus
import alexandria.core.normalization.ChapterKind
import alexandria.core.normalization.ChapterNumber
import alexandria.core.ranking.ProviderHealth
import alexandria.core.reconciliation.CanonicalChapter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What a series' state remembers of one linked provider's chapter list, so a library update can decide without the
 * list itself (which may have been evicted from the bounded list cache) whether to ask the provider again.
 * Small on purpose: it travels in the host's manga memo.
 */
@Serializable
data class ListMark(
    /** When the list was last known to be current: fetched, or confirmed unchanged by the provider's update feed. */
    @SerialName("t") val at: Long,
    /** Highest main chapter number in it ("152", "10.5"). */
    @SerialName("h") val head: String? = null,
    /** Hash of its chapter ids: equal hashes, same list. */
    @SerialName("x") val hash: Int = 0,
    /** Chapters in it. */
    @SerialName("n") val size: Int = 0,
    /**
     * Chapters no other linked provider listed when the series' list was last built (null: not recorded yet). Decides
     * whether this provider failing can cost chapters on a host that does not pass its chapters back.
     */
    @SerialName("e") val exclusive: Int? = null,
)

/**
 * Library-update policy: which linked providers are asked, and how often.
 *
 *  - **Primary** ([primary]): the linked provider whose list reached the highest chapter (freshest), ties broken by
 *    reliability and latency. An explicit library update always asks it (a list fetched in the last [MIN_INTERVAL] is
 *    reused: two updates in a row), so a chapter released on it is found by the next update whatever the series'
 *    schedule predicted. Only a finished or long-dormant series reuses its primary list, for at most
 *    [FINISHED_PRIMARY_INTERVAL] (a daily update still asks every day).
 *  - **Leaders** ([leaders]): the primary and the next freshest provider. A provider without a mark is always asked
 *    (nothing is known about it).
 *  - **Adaptive interval** ([interval]) for the other leader: from the series' publication activity. A chapter is
 *    "due" when the time since the last release approaches the usual gap between releases; until then it is checked
 *    less often. Finished and long-inactive series are checked rarely. Without history the interval is [MIN_INTERVAL].
 *  - Non-leaders are asked at most every [SECONDARY_INTERVAL] (or the adaptive interval when longer): they back the
 *    primary up for gaps and fallback, and a new chapter appears on the freshest provider first.
 *
 * Adaptive scheduling therefore only thins out the secondary checks; it never decides that the freshest list need not
 * be looked at. (1.6.12 before this applied the adaptive interval, up to [MAX_ACTIVE_INTERVAL], to every leader: an
 * early or bonus release could wait up to 36 h for an explicit update to list it.)
 *
 * A provider's update feed overrides the interval in both directions (see [UpdateFeeds]): an entry newer than the
 * last check means "ask now", a feed covering the whole time since the last check without one means "unchanged".
 */
object RefreshPolicy {
    const val LEADERS = 2
    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE
    const val DAY = 24 * HOUR

    /** Shortest time between two library-update fetches of one list (two updates in a row reuse it). */
    const val MIN_INTERVAL = 15 * MINUTE
    const val SECONDARY_INTERVAL = 6 * HOUR

    /** Longest a due list is reused because its provider is out of rate-limit tokens (see Aggregator.planRefresh). */
    const val MAX_DEFER = 48 * HOUR

    /** Longest interval for a series that is still publishing. */
    const val MAX_ACTIVE_INTERVAL = 36 * HOUR

    /** Longest an explicit library update reuses the primary list of a finished or dormant series. */
    const val FINISHED_PRIMARY_INTERVAL = 20 * HOUR

    /** Interval of a finished series, or one without a release for [DORMANT_AFTER]. */
    const val DORMANT_INTERVAL = 72 * HOUR
    const val DORMANT_AFTER = 180 * DAY
    const val QUIET_AFTER = 60 * DAY

    fun interval(cadenceMs: Long?, lastReleaseAt: Long?, status: PublicationStatus, now: Long): Long {
        val since = lastReleaseAt?.let { now - it }
        if (status == PublicationStatus.COMPLETED || status == PublicationStatus.CANCELLED || (since != null && since > DORMANT_AFTER)) return DORMANT_INTERVAL
        if (since != null && since > QUIET_AFTER) return MAX_ACTIVE_INTERVAL
        if (cadenceMs == null || since == null || cadenceMs <= 0) return MIN_INTERVAL
        // Due (the usual gap is nearly over) or overdue: check on every update, at most hourly.
        if (since >= cadenceMs * 6 / 10) return MIN_INTERVAL
        // Just released: the next one is not expected for a while.
        return (cadenceMs / 4).coerceIn(MIN_INTERVAL, MAX_ACTIVE_INTERVAL)
    }

    /** How long an explicit library update may reuse the primary provider's list (see the class comment). */
    fun primaryInterval(lastReleaseAt: Long?, status: PublicationStatus, now: Long): Long {
        val finished = status == PublicationStatus.COMPLETED || status == PublicationStatus.CANCELLED
        val dormant = lastReleaseAt != null && now - lastReleaseAt > DORMANT_AFTER
        return if (finished || dormant) FINISHED_PRIMARY_INTERVAL else MIN_INTERVAL
    }

    /** Median gap between the last releases of main chapters, and the latest release time (null when unknown). */
    fun cadence(chapters: List<CanonicalChapter>): Pair<Long?, Long?> {
        val times = chapters.asSequence().filter { it.identity.kind == ChapterKind.MAIN }.mapNotNull { it.earliestUpload }.filter { it > 0 }
            .sorted().toList()
        val last = times.lastOrNull()
        val gaps = times.takeLast(11).zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
        val median = gaps.takeIf { it.size >= 2 }?.let { it[it.size / 2] }
        return median to last
    }

    /** Providers with a mark, freshest first (highest chapter, then reliability, then latency). */
    private fun byFreshness(bound: Collection<String>, marks: Map<String, ListMark>, health: ProviderHealth?): List<String> =
        bound.filter { marks[it] != null }.sortedWith(
            compareByDescending<String> { marks[it]?.head?.let(ChapterNumber::parse) ?: ChapterNumber(-1) }
                .thenByDescending { health?.get(it)?.successRate ?: 0.0 }
                .thenBy { health?.get(it)?.avgLatencyMs?.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
                .thenBy { it },
        )

    /** The freshest provider with a mark among [bound] (see the class comment); null when none has one. */
    fun primary(bound: Collection<String>, marks: Map<String, ListMark>, health: ProviderHealth?): String? =
        byFreshness(bound, marks, health).firstOrNull()

    /** Providers asked on every library update, or by the adaptive interval (see the class comment). */
    fun leaders(bound: Collection<String>, marks: Map<String, ListMark>, health: ProviderHealth?): Set<String> {
        val unknown = bound.filter { marks[it] == null }
        return (unknown + byFreshness(bound, marks, health).take(LEADERS)).toSet()
    }

    fun mark(chapters: List<alexandria.core.model.SourceChapter>, at: Long, head: ChapterNumber?, exclusive: Int? = null): ListMark =
        ListMark(at, head?.toString(), chapters.map { it.id }.sorted().hashCode(), chapters.size, exclusive)
}
