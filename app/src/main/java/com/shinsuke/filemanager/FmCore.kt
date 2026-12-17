package com.shinsuke.filemanager

import android.graphics.Bitmap
import java.nio.ByteBuffer

import java.io.File

object FmCore {
    init {
        System.loadLibrary("fmcore")
    }

    external fun extInit(path: String)
    external fun listDir(path: String, showHidden: Boolean): String
    external fun walkStat(path: String): String
    external fun copyMove(paths: String, dst: String, move: Boolean): Boolean
    external fun copyMoveWithMode(paths: String, dst: String, move: Boolean, conflictMode: Int): Boolean
    external fun rename(a: String, b: String): Boolean
    external fun mkdir(p: String): Boolean
    external fun deletePaths(paths: String): Boolean
    external fun zip(paths: String, dest: String): Boolean
    external fun unzip(zip: String, dest: String): Boolean
    external fun trashMove(paths: String): Boolean
    external fun trashList(): String
    external fun trashRestore(name: String): Boolean
    external fun trashEmpty(): Boolean
    external fun trashStats(): String
    external fun search(path: String, query: String, limit: Int): String
    external fun scanMediaBuckets(root: String, kind: Int, showHidden: Boolean): String
    external fun listMediaDir(dir: String, kind: Int, showHidden: Boolean): String
    external fun decodeImage(path: String, maxDim: Int): ByteArray?
    external fun imageInfo(path: String): String
    external fun thumbInit(cacheDir: String)
    external fun thumbHas(key: String): Boolean
    external fun thumbGet(key: String): ByteArray?
    external fun thumbPut(key: String, data: ByteArray)
    external fun extractExifThumb(path: String): ByteArray?
    external fun thumbWarmBatch(items: String, maxDim: Int): Int
    external fun thumbWarmCancel()
    external fun microGet(key: String): ByteArray?
    external fun microPut(key: String, data: ByteArray)
    external fun thumbCacheBytes(): Long
    external fun thumbCacheClear(): Boolean
    external fun fillAtlasFromMmap(
        hashes: LongArray,
        dstSlots: IntArray,
        atlasBitmap: Bitmap,
        tileDim: Int,
        outHitMask: ByteArray
    ): Int
    external fun microGetIntoBitmap(hash: Long, dstBitmap: Bitmap): Boolean
    external fun ultraPutHash(hash: Long, data: ByteArray): Boolean
    external fun ultraHasHash(hash: Long): Boolean
    external fun thumbCacheFlags(hash: Long): Int
    external fun microPutHash(hash: Long, data: ByteArray): Boolean
    external fun thumbFlush()
    external fun thumbSetWarmPaused(paused: Boolean)
    external fun thumbWarmGeneration(): Long
    external fun thumbWarmExifBatch(items: String): Int
    external fun thumbWarmExifBatchGen(items: String, expectedGen: Long): Int
    external fun fillDirectBufferFromMmap(
        hashes: LongArray,
        tileDim: Int,
        directBuf: ByteBuffer,
        outHitMask: ByteArray
    ): Int
    external fun fillDirectBufferFromMmapCount(
        hashes: LongArray,
        count: Int,
        tileDim: Int,
        directBuf: ByteBuffer,
        outHitMask: ByteArray
    ): Int
    external fun remoteList(conn: String, path: String): String
    external fun remoteDownload(conn: String, rpath: String, local: String): Boolean
    external fun remoteUpload(conn: String, local: String, rpath: String): Boolean
    external fun remoteMkdir(conn: String, path: String): Boolean
    external fun remoteDelete(conn: String, path: String, isDir: Boolean): Boolean
    external fun discover(timeoutMs: Int): String

    fun join(paths: List<File>): String = paths.joinToString("\u0001") { it.absolutePath }

    fun parseEntries(s: String): List<Array<String>> =
        s.split('\u0002').filter { it.isNotEmpty() }
            .map { it.split('\u0001').toTypedArray() }

    fun unesc(s: String): String {
        if (!s.contains('%')) return s
        val out = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.write(code)
                    i += 3
                    continue
                }
            }
            if (c.code < 0x80) {
                out.write(c.code)
            } else {
                out.write(c.toString().toByteArray(Charsets.UTF_8))
            }
            i++
        }
        return out.toString(Charsets.UTF_8.name())
    }
}