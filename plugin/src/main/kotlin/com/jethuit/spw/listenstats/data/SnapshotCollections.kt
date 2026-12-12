package com.jethuit.spw.listenstats.data

/**
 * Share the cold snapshot across playback ticks. Keep only the latest value per changed key,
 * compacting occasionally so a long session cannot build a chain of previous snapshots.
 */
private class ChangedMap<K, V : Any>(
    val base: Map<K, V>,
    val changes: Map<K, V?>
) : AbstractMap<K, V>() {
    override fun get(key: K): V? = if (key in changes) changes[key] else base[key]
    override fun containsKey(key: K) = get(key) != null

    override val size = base.size + changes.count { (key, value) -> key !in base && value != null } -
        changes.count { (key, value) -> key in base && value == null }

    override val entries: Set<Map.Entry<K, V>> = object : AbstractSet<Map.Entry<K, V>>() {
        override val size get() = this@ChangedMap.size
        override fun iterator() = sequence<Map.Entry<K, V>> {
            for (entry in base.entries) {
                if (entry.key !in changes) yield(entry)
                else changes[entry.key]?.let { yield(java.util.AbstractMap.SimpleImmutableEntry(entry.key, it)) }
            }
            for ((key, value) in changes) {
                if (value != null && key !in base) yield(java.util.AbstractMap.SimpleImmutableEntry(key, value))
            }
        }.iterator()
    }
}

internal fun <K, V : Any> Map<K, V>.updated(changes: Map<K, V?>): Map<K, V> {
    if (changes.isEmpty()) return this
    val next = if (this is ChangedMap<K, V>) ChangedMap(base, this.changes + changes) else ChangedMap(this, changes)
    return if (next.changes.size > 128) LinkedHashMap(next) else next
}

/** Details iterate by track. Random access alone pays for a flat list. */
internal class TrackEvents(
    private val groups: Map<String, List<ListeningEvent>>,
    override val size: Int
) : AbstractList<ListeningEvent>() {
    private val flat by lazy { groups.values.flatten() }
    override fun get(index: Int) = flat[index]
    override fun iterator() = groups.values.asSequence().flatten().iterator()
}
