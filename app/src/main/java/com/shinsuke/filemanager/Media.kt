package com.shinsuke.filemanager

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File

data class ThumbIdentity(
    val key: String,
    val hash: Long
)

data class MediaRow(
    val id: Long,
    val name: String,
    val size: Long,
    val mtime: Long,
    val mime: String?,
    val path: String? = null
) {
    @Volatile
    @Transient
    var cachedThumbIdentity: ThumbIdentity? = null

    @Volatile
    @Transient
    var cachedUri: Uri? = null

    @Volatile
    @Transient
    private var cachedSelectionKey: String? = null

    val selectionKey: String
        get() = cachedSelectionKey ?: (if (id >= 0) "id:$id" else "p:${path ?: name}").also {
            cachedSelectionKey = it
        }
}

data class MediaBucket(
    val bucketId: String,
    val name: String,
    val count: Int,
    val totalBytes: Long,
    val latestId: Long,
    val latestMtime: Long,
    val samplePath: String?,
    val isFallbackDir: Boolean = false
)

sealed class GridEntry {
    data class DateTile(val ym: String, val day: String, val dow: String, val mtime: Long) : GridEntry()
    data class MediaItem(val row: MediaRow) : GridEntry()
}

object Media {
    private val cols = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.DATE_MODIFIED,
        MediaStore.Files.FileColumns.MIME_TYPE,
        MediaStore.Files.FileColumns.DATA
    )

    private fun normTime(raw: Long): Long = if (raw < 10_000_000_000L) raw * 1000L else raw

    fun hasAllAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    fun hasAllAccess(ctx: Context): Boolean = if (Build.VERSION.SDK_INT >= 30) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** returns longArrayOf(count, totalBytes) or null */
    fun aggregate(ctx: Context, uri: Uri, selection: String? = null, args: Array<String>? = null): LongArray? {
        return try {
            var count = 0L
            var total = 0L
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), selection, args, null)?.use { c ->
                while (c.moveToNext()) {
                    count++
                    total += c.getLong(0)
                }
            }
            longArrayOf(count, total)
        } catch (_: Throwable) {
            null
        }
    }

    fun queryAll(
        ctx: Context,
        uri: Uri,
        selection: String?,
        args: Array<String>?,
        sortCol: String,
        sortDesc: Boolean,
        maxLimit: Int = 0,
        cancelSignal: CancellationSignal? = null
    ): List<MediaRow> {
        val out = ArrayList<MediaRow>()
        try {
            val dir = if (sortDesc) "DESC" else "ASC"
            val cursor = if (Build.VERSION.SDK_INT >= 30 && maxLimit > 0) {
                val bundle = Bundle().apply {
                    if (selection != null) putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    if (args != null) putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                    putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "$sortCol $dir")
                    putInt(ContentResolver.QUERY_ARG_LIMIT, maxLimit)
                }
                ctx.contentResolver.query(uri, cols, bundle, cancelSignal)
            } else {
                ctx.contentResolver.query(uri, cols, selection, args, "$sortCol $dir", cancelSignal)
            }
            cursor?.use { c ->
                while (c.moveToNext()) {
                    if (cancelSignal?.isCanceled == true) break
                    val mtime = normTime(c.getLong(3))
                    val path = c.getString(5)
                    val name = c.getString(1) ?: path?.let { File(it).name } ?: ""
                    out.add(MediaRow(c.getLong(0), name, c.getLong(2), mtime, c.getString(4), path))
                    if (maxLimit > 0 && out.size >= maxLimit) break
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun queryAllStreaming(
        ctx: Context,
        uri: Uri,
        selection: String?,
        args: Array<String>?,
        sortCol: String,
        sortDesc: Boolean,
        firstChunkSize: Int = 240,
        cancelSignal: CancellationSignal? = null,
        onFirstChunk: (List<MediaRow>) -> Unit
    ): List<MediaRow> {
        val out = ArrayList<MediaRow>()
        var sentFirst = false
        try {
            val dir = if (sortDesc) "DESC" else "ASC"
            ctx.contentResolver.query(uri, cols, selection, args, "$sortCol $dir", cancelSignal)?.use { c ->
                while (c.moveToNext()) {
                    if (cancelSignal?.isCanceled == true) break
                    val mtime = normTime(c.getLong(3))
                    val path = c.getString(5)
                    val name = c.getString(1) ?: path?.let { File(it).name } ?: ""
                    out.add(MediaRow(c.getLong(0), name, c.getLong(2), mtime, c.getString(4), path))
                    if (!sentFirst && out.size >= firstChunkSize) {
                        sentFirst = true
                        onFirstChunk(ArrayList(out))
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun queryPaged(
        ctx: Context,
        uri: Uri,
        selection: String?,
        args: Array<String>?,
        sortCol: String,
        sortDesc: Boolean,
        limit: Int,
        offset: Int
    ): List<MediaRow> {
        val out = ArrayList<MediaRow>()
        var queried = false
        try {
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bundle = Bundle().apply {
                    if (!selection.isNullOrEmpty()) {
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    }
                    if (args != null && args.isNotEmpty()) {
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                    }
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(sortCol))
                    putInt(
                        ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        if (sortDesc) ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                        else ContentResolver.QUERY_SORT_DIRECTION_ASCENDING
                    )
                    putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                    putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
                }
                ctx.contentResolver.query(uri, cols, bundle, null)
            } else {
                val dir = if (sortDesc) "DESC" else "ASC"
                ctx.contentResolver.query(uri, cols, selection, args, "$sortCol $dir LIMIT $limit OFFSET $offset")
            }
            cursor?.use { c ->
                queried = true
                while (c.moveToNext()) {
                    val mtime = normTime(c.getLong(3))
                    val path = c.getString(5)
                    val name = c.getString(1) ?: path?.let { File(it).name } ?: ""
                    out.add(MediaRow(c.getLong(0), name, c.getLong(2), mtime, c.getString(4), path))
                }
            }
        } catch (_: Throwable) {
        }
        if ((!queried || (offset == 0 && out.isEmpty())) && offset == 0) {
            try {
                val dir = if (sortDesc) "DESC" else "ASC"
                ctx.contentResolver.query(uri, cols, selection, args, "$sortCol $dir")?.use { c ->
                    var n = 0
                    while (c.moveToNext() && n < limit) {
                        val mtime = normTime(c.getLong(3))
                        val path = c.getString(5)
                        val name = c.getString(1) ?: path?.let { File(it).name } ?: ""
                        out.add(MediaRow(c.getLong(0), name, c.getLong(2), mtime, c.getString(4), path))
                        n++
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    fun queryBuckets(ctx: Context, uri: Uri, mode: Int, showHidden: Boolean = false): List<MediaBucket> {
        if (!showHidden) {
            val proj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.BUCKET_ID,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATA
            )
            val map = LinkedHashMap<String, BucketAcc>()
            try {
                ctx.contentResolver.query(
                    uri,
                    proj,
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val path = c.getString(5)
                        val rawBid = c.getString(1)
                        val rawBname = c.getString(2)
                        val parentFile = if (rawBid == null || rawBname == null) path?.let { File(it).parentFile } else null
                        val bid = rawBid ?: parentFile?.absolutePath ?: "0"
                        val bname = rawBname ?: parentFile?.name ?: "内部ストレージ"
                        val size = c.getLong(3)
                        val mtime = normTime(c.getLong(4))
                        val acc = map[bid]
                        if (acc == null) {
                            map[bid] = BucketAcc(bid, bname, 1, size, id, mtime, path)
                        } else {
                            acc.count++
                            acc.totalBytes += size
                            if (mtime > acc.latestMtime) {
                                acc.latestMtime = mtime
                                acc.latestId = id
                                acc.samplePath = path
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (map.isNotEmpty()) {
                return map.values.map {
                    MediaBucket(it.id, it.name, it.count, it.totalBytes, it.latestId, it.latestMtime, it.samplePath, false)
                }.sortedByDescending { it.latestMtime }
            }
        }
        if (hasAllAccess()) {
            return scanNativeBuckets(mode, showHidden)
        }
        return emptyList()
    }

    private fun scanNativeBuckets(mode: Int, showHidden: Boolean): List<MediaBucket> {
        val raw = FmCore.scanMediaBuckets(Util.extRoot.absolutePath, mode, showHidden)
        val out = ArrayList<MediaBucket>()
        for (f in FmCore.parseEntries(raw)) {
            if (f.size < 6) continue
            val dirPath = FmCore.unesc(f[0])
            val dirName = FmCore.unesc(f[1])
            val cnt = f[2].toIntOrNull() ?: 0
            val bytes = f[3].toLongOrNull() ?: 0L
            val mtime = f[4].toLongOrNull() ?: 0L
            val sample = FmCore.unesc(f[5])
            out.add(MediaBucket(dirPath, dirName, cnt, bytes, -1L, mtime, sample, true))
        }
        return out
    }

    fun queryFallbackFiles(dirPath: String, mode: Int, showHidden: Boolean = false): List<MediaRow> {
        val raw = FmCore.listMediaDir(dirPath, mode, showHidden)
        val out = ArrayList<MediaRow>()
        for (f in FmCore.parseEntries(raw)) {
            if (f.size < 4) continue
            val name = FmCore.unesc(f[0])
            val fullPath = FmCore.unesc(f[1])
            val size = f[2].toLongOrNull() ?: 0L
            val mtime = f[3].toLongOrNull() ?: 0L
            out.add(MediaRow(-1L, name, size, mtime, Util.mimeFor(File(fullPath)), fullPath))
        }
        return out
    }

    private class BucketAcc(
        val id: String,
        val name: String,
        var count: Int,
        var totalBytes: Long,
        var latestId: Long,
        var latestMtime: Long,
        var samplePath: String?
    )

    fun docSelection(): Pair<String, Array<String>> {
        val exts = listOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv",
            "json", "xml", "html", "htm", "epub", "odt", "ods", "odp"
        )
        val sb = StringBuilder()
        val args = ArrayList<String>()
        exts.forEachIndexed { i, e ->
            if (i > 0) sb.append(" OR ")
            sb.append(MediaStore.Files.FileColumns.DATA).append(" LIKE ?")
            args.add("%.$e")
        }
        return Pair(sb.toString(), args.toTypedArray())
    }

    fun uriFor(id: Long, mode: Int): Uri = when (mode) {
        MediaBrowserActivity.M_IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        MediaBrowserActivity.M_VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        MediaBrowserActivity.M_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Files.getContentUri("external")
    }.buildUpon().appendPath(id.toString()).build()
}
