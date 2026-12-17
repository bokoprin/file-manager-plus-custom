package com.shinsuke.filemanager

import java.io.File

object FileClipboard {
    val files = ArrayList<File>()
    var isMove: Boolean = false
        private set

    fun hasItems(): Boolean = files.isNotEmpty()

    fun set(list: List<File>, move: Boolean) {
        files.clear()
        files.addAll(list)
        isMove = move
    }

    fun clear() {
        files.clear()
        isMove = false
    }
}
