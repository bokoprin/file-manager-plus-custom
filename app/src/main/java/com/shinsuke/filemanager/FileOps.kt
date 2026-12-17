package com.shinsuke.filemanager

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object FileOps {

    fun trashDir(): File = File(Util.extRoot, ".fm_trash")

    suspend fun copyWithMode(files: List<File>, dstDir: File, conflictMode: Int): Boolean =
        withContext(Dispatchers.IO) {
            FmCore.copyMoveWithMode(FmCore.join(files), dstDir.absolutePath, false, conflictMode)
        }

    suspend fun moveWithMode(files: List<File>, dstDir: File, conflictMode: Int): Boolean =
        withContext(Dispatchers.IO) {
            FmCore.copyMoveWithMode(FmCore.join(files), dstDir.absolutePath, true, conflictMode)
        }

    suspend fun copy(files: List<File>, dstDir: File, onProgress: (Int, Int) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            onProgress(1, 1)
            FmCore.copyMove(FmCore.join(files), dstDir.absolutePath, false)
        }

    suspend fun move(files: List<File>, dstDir: File, onProgress: (Int, Int) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            onProgress(1, 1)
            FmCore.copyMove(FmCore.join(files), dstDir.absolutePath, true)
        }

    suspend fun deleteToTrash(files: List<File>): Boolean = withContext(Dispatchers.IO) {
        FmCore.trashMove(FmCore.join(files))
    }

    suspend fun deletePermanent(files: List<File>): Boolean = withContext(Dispatchers.IO) {
        FmCore.deletePaths(FmCore.join(files))
    }

    suspend fun restore(name: String): Boolean = withContext(Dispatchers.IO) {
        FmCore.trashRestore(name)
    }

    suspend fun emptyTrash(): Boolean = withContext(Dispatchers.IO) {
        FmCore.trashEmpty()
    }

    suspend fun trashStats(): Pair<Long, Int> = withContext(Dispatchers.IO) {
        val parts = FmCore.trashStats().split('\u0001')
        Pair(parts.getOrNull(0)?.toLongOrNull() ?: 0L, parts.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    suspend fun zip(files: List<File>, dest: File, onProgress: (Int, Int) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            onProgress(1, 1)
            FmCore.zip(FmCore.join(files), dest.absolutePath)
        }

    suspend fun unzip(zip: File, destDir: File, onProgress: (Int, Int) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            onProgress(1, 1)
            FmCore.unzip(zip.absolutePath, destDir.absolutePath)
        }
}