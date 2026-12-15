package com.shinsuke.filemanager

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class Node(
    val file: File,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long
) {
    constructor(f: File) : this(f, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified())
    val name: String get() = file.name
    val path: String get() = file.absolutePath
}

object SortKey {
    const val NAME = 0
    const val SIZE = 1
    const val MTIME = 2
}

fun sortNodes(list: MutableList<Node>, key: Int, asc: Boolean) {
    val cmp: (Node, Node) -> Int = when (key) {
        SortKey.SIZE -> { a, b -> a.size.compareTo(b.size) }
        SortKey.MTIME -> { a, b -> a.mtime.compareTo(b.mtime) }
        else -> { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
    }
    list.sortWith { a, b ->
        val d = if (a.isDir && !b.isDir) -1 else if (!a.isDir && b.isDir) 1 else 0
        if (d != 0) d else { val c = cmp(a, b); if (asc) c else -c }
    }
}

suspend fun listDirAsync(dir: File, showHidden: Boolean, key: Int, asc: Boolean): List<Node> =
    withContext(Dispatchers.IO) {
        val out = ArrayList<Node>()
        val raw = FmCore.listDir(dir.absolutePath, showHidden)
        for (f in FmCore.parseEntries(raw)) {
            if (f.size < 4) continue
            val isDir = f[1] == "1"
            out.add(
                Node(
                    File(dir, FmCore.unesc(f[0])),
                    isDir,
                    f[2].toLongOrNull() ?: 0L,
                    f[3].toLongOrNull() ?: 0L
                )
            )
        }
        sortNodes(out, key, asc)
        out
    }