package com.shinsuke.filemanager

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import java.io.File

data class MediaRow(
    val id: Long,
    val name: String,
    val size: Long,
    val mtime: Long,
    val mime: String?,
    val path: String? = null
)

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

object Media {
    private val cols = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.DATE_MODIFIED,
        MediaStore.Files.FileColumns.MIME_TYPE,
        MediaStore.Files.FileColumns.DATA
    )

    private val imgExts = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
    private val vidExts = setOf("mp4", "mkv", "mov", "avi", "3gp", "webm", "m4v", "ts")
    private val audExts = setOf("mp3", "wav", "m4a", "flac", "ogg", "aac", "opus", "amr")

    private fun normTime(raw: Long): Long = if (raw < 10_000_000_000L) raw * 1000L else raw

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
                while (c.moveToNext()) {
                    val mtime = normTime(c.getLong(3))
                    val path = c.getString(5)
                    val name = c.getString(1) ?: path?.let { File(it).name } ?: ""
                    out.add(MediaRow(c.getLong(0), name, c.getLong(2), mtime, c.getString(4), path))
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun queryBuckets(ctx: Context, uri: Uri, mode: Int): List<MediaBucket> {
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
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bundle = Bundle().apply {
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns.DATE_MODIFIED))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                }
                ctx.contentResolver.query(uri, proj, bundle, null)
            } else {
                ctx.contentResolver.query(uri, proj, null, null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")
            }
            cursor?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val path = c.getString(5)
                    val parentFile = path?.let { File(it).parentFile }
                    val bid = c.getString(1) ?: parentFile?.absolutePath ?: "0"
                    val bname = c.getString(2) ?: parentFile?.name ?: "内部ストレージ"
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
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
            return scanFallbackBuckets(mode)
        }
        return emptyList()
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

    private fun extsForMode(mode: Int): Set<String> = when (mode) {
        MediaBrowserActivity.M_IMAGES -> imgExts
        MediaBrowserActivity.M_VIDEOS -> vidExts
        else -> audExts
    }

    private fun scanFallbackBuckets(mode: Int): List<MediaBucket> {
        val exts = extsForMode(mode)
        val root = Util.extRoot
        val candidates = ArrayList<File>()
        val topNames = listOf("DCIM", "Pictures", "Download", "Movies", "Music", "Documents", "Screenshots")
        topNames.forEach { n ->
            val d = File(root, n)
            if (d.isDirectory) candidates.add(d)
        }
        root.listFiles()?.forEach { f ->
            if (f.isDirectory && !f.name.startsWith('.') && f.name != "Android" && !candidates.contains(f)) {
                candidates.add(f)
            }
        }
        val buckets = LinkedHashMap<String, BucketAcc>()
        val visited = HashSet<String>()
        val stack = ArrayDeque<Pair<File, Int>>()
        candidates.forEach { stack.addLast(it to 0) }
        while (stack.isNotEmpty()) {
            val (dir, depth) = stack.removeFirst()
            val abs = dir.absolutePath
            if (!visited.add(abs) || depth > 3) continue
            val children = dir.listFiles() ?: continue
            for (f in children) {
                if (f.name.startsWith('.')) continue
                if (f.isDirectory) {
                    if (depth < 3 && f.name != "Android") stack.addLast(f to (depth + 1))
                } else if (f.extension.lowercase() in exts) {
                    val acc = buckets[abs]
                    val len = f.length()
                    val mt = f.lastModified()
                    if (acc == null) {
                        buckets[abs] = BucketAcc(abs, dir.name, 1, len, -1L, mt, abs)
                        buckets[abs]?.samplePath = f.absolutePath
                    } else {
                        acc.count++
                        acc.totalBytes += len
                        if (mt > acc.latestMtime) {
                            acc.latestMtime = mt
                            acc.samplePath = f.absolutePath
                        }
                    }
                }
            }
        }
        return buckets.values.map {
            MediaBucket(it.id, it.name, it.count, it.totalBytes, -1L, it.latestMtime, it.samplePath, true)
        }.sortedByDescending { it.latestMtime }
    }

    fun queryFallbackFiles(dirPath: String, mode: Int): List<MediaRow> {
        val exts = extsForMode(mode)
        val dir = File(dirPath)
        val files = dir.listFiles() ?: return emptyList()
        return files.asSequence()
            .filter { it.isFile && !it.name.startsWith('.') && it.extension.lowercase() in exts }
            .sortedByDescending { it.lastModified() }
            .map { MediaRow(-1L, it.name, it.length(), it.lastModified(), Util.mimeFor(it), it.absolutePath) }
            .toList()
    }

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
