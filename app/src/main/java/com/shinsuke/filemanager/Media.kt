package com.shinsuke.filemanager

import android.content.Context
import android.net.Uri
import android.provider.MediaStore

data class MediaRow(val id: Long, val name: String, val size: Long, val mtime: Long, val mime: String?)

object Media {
    private val cols = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.Files.FileColumns.DISPLAY_NAME,
        MediaStore.Files.FileColumns.SIZE,
        MediaStore.Files.FileColumns.DATE_MODIFIED,
        MediaStore.Files.FileColumns.MIME_TYPE
    )

    /** returns longArrayOf(count, totalBytes) or null */
    fun aggregate(ctx: Context, uri: Uri, selection: String? = null, args: Array<String>? = null): LongArray? {
        try {
            ctx.contentResolver.query(uri, arrayOf("COUNT(*)", "SUM(_size)"), selection, args, null)?.use { c ->
                if (c.moveToFirst()) return longArrayOf(c.getInt(0).toLong(), c.getLong(1))
            }
        } catch (_: Throwable) {
        }
        return null
    }

    /** sortFull must include LIMIT/OFFSET, e.g. "date_added DESC LIMIT 200 OFFSET 0" */
    fun query(ctx: Context, uri: Uri, selection: String?, args: Array<String>?, sortFull: String): List<MediaRow> {
        val out = ArrayList<MediaRow>()
        try {
            ctx.contentResolver.query(uri, cols, selection, args, sortFull)?.use { c ->
                while (c.moveToNext()) {
                    val raw = c.getLong(3)
                    val mtime = if (raw < 10_000_000_000L) raw * 1000L else raw
                    out.add(MediaRow(c.getLong(0), c.getString(1) ?: "", c.getLong(2), mtime, c.getString(4)))
                }
            }
        } catch (_: Throwable) {
        }
        return out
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