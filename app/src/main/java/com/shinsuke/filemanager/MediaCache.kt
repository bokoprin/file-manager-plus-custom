package com.shinsuke.filemanager

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory Stale-While-Revalidate (SWR) cache for home tile subtitles,
 * media folder buckets, and media item lists so returning to screens renders in 0ms.
 */
object MediaCache {
    val homeSubs = ConcurrentHashMap<Int, String>()
    val buckets = ConcurrentHashMap<String, List<MediaBucket>>()
    val rows = ConcurrentHashMap<String, List<MediaRow>>()

    fun bucketsKey(mode: Int, showHidden: Boolean): String =
        "$mode|$showHidden"

    fun rowsKey(
        mode: Int,
        bucketId: String?,
        isFallbackDir: Boolean,
        showHidden: Boolean,
        sortKey: Int,
        sortAsc: Boolean
    ): String = "$mode|${bucketId ?: "*"}|$isFallbackDir|$showHidden|$sortKey|$sortAsc"

    fun invalidateMode(mode: Int) {
        val prefix = "$mode|"
        buckets.keys.filter { it.startsWith(prefix) }.forEach { buckets.remove(it) }
        rows.keys.filter { it.startsWith(prefix) }.forEach { rows.remove(it) }
    }

    fun invalidateAll() {
        homeSubs.clear()
        buckets.clear()
        rows.clear()
    }
}
