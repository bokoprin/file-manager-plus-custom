package com.shinsuke.filemanager

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object Util {
    val extRoot: File get() = Environment.getExternalStorageDirectory()

    fun formatSize(b: Long): String {
        if (b < 1024) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        if (gb < 1024) return String.format(Locale.US, "%.1f GB", gb)
        return String.format(Locale.US, "%.2f TB", gb / 1024.0)
    }

    private val timeFmt: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US)

    private val ymFmt: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy/MM", Locale.US)

    fun formatTime(m: Long): String =
        timeFmt.format(Instant.ofEpochMilli(m).atZone(ZoneId.systemDefault()))

    fun formatYearMonth(m: Long): String =
        if (m > 0L) ymFmt.format(Instant.ofEpochMilli(m).atZone(ZoneId.systemDefault())) else ""

    fun mimeFor(f: File): String {
        val ext = f.extension.lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return when (ext) {
            "md" -> "text/markdown"
            "json" -> "application/json"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    fun isImageFile(f: File): Boolean =
        !f.isDirectory && f.extension.lowercase() in setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif"
        )

    fun iconFor(f: File): Int {
        if (f.isDirectory) return R.drawable.ic_folder
        return when (f.extension.lowercase()) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg" -> R.drawable.ic_image
            "mp3", "wav", "m4a", "flac", "ogg", "aac", "opus", "amr" -> R.drawable.ic_audio
            "mp4", "mkv", "mov", "avi", "3gp", "webm", "m4v", "ts" -> R.drawable.ic_video
            "apk" -> R.drawable.ic_app
            "zip", "rar", "7z", "tar", "gz" -> R.drawable.ic_zip
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "json",
            "xml", "html", "htm", "epub", "odt", "ods", "odp" -> R.drawable.ic_doc
            else -> R.drawable.ic_file
        }
    }

    fun openFile(ctx: Context, f: File) {
        try {
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
            openUri(ctx, uri, mimeFor(f))
        } catch (t: Throwable) {
            toast(ctx, "開けません: ${t.message}")
        }
    }

    fun openUri(ctx: Context, uri: Uri, mime: String) {
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            ctx.startActivity(i)
        } catch (t: Throwable) {
            toast(ctx, "対応アプリがありません")
        }
    }

    fun toast(ctx: Context, msg: String) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }
}