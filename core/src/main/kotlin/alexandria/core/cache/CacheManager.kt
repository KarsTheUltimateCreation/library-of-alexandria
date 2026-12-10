package alexandria.core.cache

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Minimal persistent key/value store. The extension backs it with the host's SharedPreferences. */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
    fun keys(): Set<String>
}

class InMemoryStore : KeyValueStore {
    private val map = ConcurrentHashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
    override fun keys(): Set<String> = map.keys.toSet()
}

@Serializable
private data class Envelope(val t: Long, val v: String)

/**
 * Two-level cache: an in-memory map in front of a persistent [KeyValueStore], with per-entry TTLs and a bounded
 * number of persisted entries (oldest evicted first) so the host's preference file stays small.
 *
 * [groupLimits] gives key prefixes their own persisted-entry budget (e.g. confirmed provider links), so churn in
 * one kind of entry (covers, metadata) cannot evict another. Entries whose encoding exceeds [maxPersistedChars]
 * stay in memory only. A value identical to the one persisted less than a day ago is not written again, which
 * keeps library updates of unchanged series from rewriting the store.
 *
 * Reads return the decoded object kept from the last read or write (values are immutable), so a hot entry is parsed
 * once, not on every lookup. Eviction works from an index of persisted keys and their write times, built once from
 * the store, instead of reading and decoding every stored entry of a group on each write. Memory is bounded by entry
 * count and by total characters ([maxMemoryChars]): a few very long chapter lists cannot hold megabytes.
 */
class CacheManager(
    private val store: KeyValueStore,
    private val json: Json = DEFAULT_JSON,
    private val maxPersistedEntries: Int = 400,
    private val clock: () -> Long = System::currentTimeMillis,
    private val groupLimits: Map<String, Int> = emptyMap(),
    private val maxPersistedChars: Int = Int.MAX_VALUE,
    private val maxMemoryChars: Long = 8_000_000,
) {
    private class Entry(val t: Long, val v: String) {
        @Volatile var decoded: Any? = null
        @Volatile var decodedBy: KSerializer<*>? = null
    }

    private val memory = ConcurrentHashMap<String, Entry>()
    private val memoryChars = AtomicLong()

    /** key -> (value hash, time) of the last write to [store] by this instance. */
    private val persisted = ConcurrentHashMap<String, Pair<Int, Long>>()

    /** Persisted key (without [PREFIX]) -> write time; built from the store on first need. */
    @Volatile private var index: ConcurrentHashMap<String, Long>? = null
    private val groupCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val indexLock = Any()

    fun <T> get(key: String, serializer: KSerializer<T>, maxAgeMillis: Long): T? {
        val e = memory[key] ?: store.get(PREFIX + key)?.let { raw ->
            runCatching { json.decodeFromString(Envelope.serializer(), raw) }.getOrNull()
        }?.let { Entry(it.t, it.v) }?.also { remember(key, it) } ?: return null
        if (clock() - e.t > maxAgeMillis) return null
        if (e.decodedBy === serializer) {
            @Suppress("UNCHECKED_CAST")
            return e.decoded as T
        }
        val value = runCatching { json.decodeFromString(serializer, e.v) }.getOrNull() ?: return null
        e.decoded = value
        e.decodedBy = serializer
        return value
    }

    fun <T> put(key: String, serializer: KSerializer<T>, value: T, persist: Boolean = true) {
        val now = clock()
        val e = Entry(now, json.encodeToString(serializer, value)).also { it.decoded = value; it.decodedBy = serializer }
        remember(key, e)
        if (!persist || e.v.length > maxPersistedChars) return
        val hash = e.v.hashCode()
        val last = persisted[key]
        if (last != null && last.first == hash && now - last.second < DAY) return
        store.put(PREFIX + key, json.encodeToString(Envelope.serializer(), Envelope(now, e.v)))
        persisted[key] = hash to now
        indexed(key, now)
        evictIfNeeded(key)
    }

    fun remove(key: String) {
        forget(key)
        persisted.remove(key)
        store.remove(PREFIX + key)
        unindexed(key)
    }

    /** Removes entries whose key starts with [prefix] (or everything when null). */
    fun clear(prefix: String? = null) {
        memory.keys.filter { prefix == null || it.startsWith(prefix) }.forEach { forget(it) }
        persisted.keys.filter { prefix == null || it.startsWith(prefix) }.forEach { persisted.remove(it) }
        store.keys().filter { it.startsWith(PREFIX + (prefix ?: "")) }.forEach { store.remove(it); unindexed(it.removePrefix(PREFIX)) }
    }

    fun persistedCount(): Int = store.keys().count { it.startsWith(PREFIX) }

    /** Persisted keys starting with [prefix] (without the store prefix), from the index: no value is read. */
    fun keys(prefix: String): List<String> = index().keys.filter { it.startsWith(prefix) }

    private fun remember(key: String, e: Entry) {
        memory.put(key, e)?.let { memoryChars.addAndGet(-it.v.length.toLong()) }
        memoryChars.addAndGet(e.v.length.toLong())
        if (memory.size > maxPersistedEntries * 2 || memoryChars.get() > maxMemoryChars) trimMemory()
    }

    private fun forget(key: String) {
        memory.remove(key)?.let { memoryChars.addAndGet(-it.v.length.toLong()) }
    }

    private fun trimMemory() {
        synchronized(memory) {
            if (memory.size <= maxPersistedEntries * 2 && memoryChars.get() <= maxMemoryChars) return
            var excess = memory.size - maxPersistedEntries
            var chars = memoryChars.get() - maxMemoryChars * 3 / 4
            for ((k, _) in memory.entries.sortedBy { it.value.t }) {
                if (excess <= 0 && chars <= 0) break
                val removed = memory.remove(k) ?: continue
                memoryChars.addAndGet(-removed.v.length.toLong())
                excess--
                chars -= removed.v.length
            }
        }
    }

    private fun groupOf(key: String): String? = groupLimits.keys.filter { key.startsWith(it) }.maxByOrNull { it.length }

    private fun groupCount(group: String?) = groupCounts.getOrPut(group ?: "") { AtomicInteger() }

    private fun index(): ConcurrentHashMap<String, Long> {
        index?.let { return it }
        synchronized(indexLock) {
            index?.let { return it }
            val built = ConcurrentHashMap<String, Long>()
            store.keys().filter { it.startsWith(PREFIX) }.forEach { k ->
                val t = store.get(k)?.let { raw -> runCatching { json.decodeFromString(Envelope.serializer(), raw).t }.getOrNull() } ?: 0L
                built[k.removePrefix(PREFIX)] = t
            }
            built.keys.forEach { groupCount(groupOf(it)).incrementAndGet() }
            index = built
            return built
        }
    }

    private fun indexed(key: String, t: Long) {
        if (index().put(key, t) == null) groupCount(groupOf(key)).incrementAndGet()
    }

    private fun unindexed(key: String) {
        val idx = index ?: return
        if (idx.remove(key) != null) groupCount(groupOf(key)).decrementAndGet()
    }

    private fun evictIfNeeded(justWritten: String) {
        val group = groupOf(justWritten)
        val limit = group?.let { groupLimits.getValue(it) } ?: maxPersistedEntries
        if (groupCount(group).get() <= limit) return
        synchronized(indexLock) {
            val members = index().entries.filter { groupOf(it.key) == group }
            if (members.size <= limit) return
            members.sortedBy { it.value }.take(members.size - limit + limit / 10).forEach { (k, _) ->
                store.remove(PREFIX + k)
                persisted.remove(k)
                unindexed(k)
            }
        }
    }

    companion object {
        const val PREFIX = "loa.cache."
        val DEFAULT_JSON = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = false }
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
