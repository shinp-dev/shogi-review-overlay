package com.shinpstudio.shogireviewoverlay

/** Never join different depths or an unfinished rewritten group into a displayed iteration. */
internal class LabMultiPv<T>(private val wanted: Int, private val key: (T) -> Any? = { it }) {
    private val working = sortedMapOf<Int, MutableMap<Int, T>>()
    private val confirmed = sortedMapOf<Int, List<T>>()
    fun record(depth: Int, rank: Int, item: T) {
        if (rank !in 1..wanted || depth < 0) return
        val group = if (rank == 1) sortedMapOf<Int, T>().also { working[depth] = it }
            else working[depth] ?: return
        group[rank] = item
        if (group.size == wanted && group.values.map(key).distinct().size == wanted) {
            confirmed[depth] = group.values.toList()
        }
    }
    fun moveRejected(depth: Int, rank: Int) { if (rank == 1) working.remove(depth) }
    fun complete(): Pair<Int, List<T>>? = confirmed.entries.lastOrNull()?.let { it.key to it.value }
    fun bestAvailable(): Pair<Int, List<T>>? = complete() ?: working.entries.lastOrNull {
        1 in it.value
    }?.let { it.key to it.value.values.distinctBy(key) }
}
