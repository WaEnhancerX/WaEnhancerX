package com.waenhancer.xposed.features.privacy

import java.util.Locale

/** Removes the entries of locked chats from the collections WhatsApp builds its screens from. */
internal object LockedRowFilter {

    /** A copy of [source] without locked rows, or null when none of its rows is locked. */
    fun list(source: List<*>, locked: Set<String>, ids: (Any) -> Collection<String>): ArrayList<Any?>? {
        val kept = source.filterTo(ArrayList<Any?>(source.size)) { it == null || !isLocked(ids(it), locked) }
        return if (kept.size == source.size) null else kept
    }

    /** As [list], for an ordered map whose values are the rows. */
    fun map(source: Map<*, *>, locked: Set<String>, ids: (Any) -> Collection<String>): LinkedHashMap<Any?, Any?>? {
        val kept = LinkedHashMap<Any?, Any?>()
        for ((key, value) in source) {
            if (value == null || !isLocked(ids(value), locked)) kept[key] = value
        }
        return if (kept.size == source.size) null else kept
    }

    /**
     * The identities to keep hiding while a screen was opened for one particular chat: a locked
     * chat the user opened on purpose must stay visible there.
     */
    fun withoutRequested(locked: Set<String>, requested: Collection<String>): Set<String> {
        if (requested.isEmpty()) return locked
        return locked - requested.mapTo(HashSet()) { normalize(it) }
    }

    fun isLocked(ids: Collection<String>, locked: Set<String>): Boolean =
        ids.any { normalize(it) in locked }

    private fun normalize(id: String): String = id.trim().lowercase(Locale.ROOT)
}
