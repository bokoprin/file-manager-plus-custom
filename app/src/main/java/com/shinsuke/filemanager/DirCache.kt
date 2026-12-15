package com.shinsuke.filemanager

import java.util.Collections

object DirCache {
    private val map = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<Node>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Node>>?): Boolean = size > 120
        }
    )

    fun get(p: String): List<Node>? = map[p]

    fun put(p: String, v: List<Node>) {
        map[p] = v
    }

    fun invalidate(p: String) {
        map.remove(p)
    }

    fun clear() {
        map.clear()
    }
}