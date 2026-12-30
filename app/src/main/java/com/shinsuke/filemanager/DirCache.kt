package com.shinsuke.filemanager

import java.util.Collections

object DirCache {
    private val map = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<Node>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Node>>?): Boolean = size > 120
        }
    )

    fun key(path: String, showHidden: Boolean, sortKey: Int, sortAsc: Boolean): String =
        "$path\u0000${if (showHidden) 1 else 0}\u0000$sortKey\u0000${if (sortAsc) 1 else 0}"

    fun get(p: String): List<Node>? = map[p]

    fun get(p: String, showHidden: Boolean, sortKey: Int, sortAsc: Boolean): List<Node>? =
        map[key(p, showHidden, sortKey, sortAsc)]

    fun put(p: String, v: List<Node>) {
        map[p] = v
    }

    fun put(p: String, showHidden: Boolean, sortKey: Int, sortAsc: Boolean, v: List<Node>) {
        map[key(p, showHidden, sortKey, sortAsc)] = v
    }

    fun invalidate(p: String) {
        map.remove(p)
        val prefix = "$p\u0000"
        synchronized(map) {
            val it = map.keys.iterator()
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) it.remove()
            }
        }
    }

    fun clear() {
        map.clear()
    }
}