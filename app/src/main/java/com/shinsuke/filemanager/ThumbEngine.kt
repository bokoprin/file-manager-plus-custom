package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ThumbPrefetchItem(
    val key: String,
    val mode: Int,
    val uri: Uri?,
    val path: String?,
    val targetSize: Int = 192
)

object ThumbEngine {
    private val l1SizeBytes: Int by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val targetBytes = (maxKb / 5) * 1024
        targetBytes.coerceIn(32 * 1024 * 1024, 64 * 1024 * 1024)
    }

    private val l1Cache: LruCache<String, Bitmap> by lazy {
        object : LruCache<String, Bitmap>(l1SizeBytes) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
    }

    private val lifoQueue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = super.offerFirst(e)
        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean =
            super.offerFirst(e, timeout, unit)
        override fun take(): Runnable = super.takeFirst()
        override fun poll(): Runnable? = super.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): Runnable? = super.pollFirst(timeout, unit)
    }

    private val workers: ThreadPoolExecutor by lazy {
        val n = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
        ThreadPoolExecutor(n, n, 30L, TimeUnit.SECONDS, lifoQueue)
    }

    private val prefetchQueue = LinkedBlockingDeque<Runnable>()
    private val prefetchExec = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, prefetchQueue)
    private val packWriter = Executors.newSingleThreadExecutor()
    private val warmExec = Executors.newSingleThreadExecutor()

    @Volatile
    private var fastScrolling = false
    private val generation = AtomicInteger(0)
    private val prefetchGen = AtomicInteger(0)
    private val warmGen = AtomicInteger(0)

    fun mediaKey(mode: Int, id: Long, path: String?, name: String): String =
        "m:$mode:$id:${path ?: name}"

    private fun bucketFor(targetSize: Int): String = when {
        targetSize <= 80 -> "S"
        targetSize <= 128 -> "M"
        else -> "L"
    }

    private fun l1Key(key: String, targetSize: Int): String = "${bucketFor(targetSize)}:$key"

    fun getCached(key: String): Bitmap? =
        l1Cache.get("L:$key") ?: l1Cache.get("M:$key") ?: l1Cache.get("S:$key")

    fun setFastScrolling(fast: Boolean) {
        fastScrolling = fast
        if (fast) clearPending()
    }

    fun clearPending() {
        generation.incrementAndGet()
        lifoQueue.clear()
    }

    fun load(
        ctx: Context,
        key: String,
        mode: Int,
        iv: ImageView,
        uri: Uri?,
        path: String?,
        targetSize: Int = 192
    ) {
        val mk = l1Key(key, targetSize)
        val cached = l1Cache.get(mk) ?: if (targetSize <= 128) l1Cache.get("L:$key") else null
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(if (mode == MediaBrowserActivity.M_VIDEOS) R.drawable.ic_video else R.drawable.ic_image)
        if (fastScrolling) return

        val gen = generation.get()
        val appCtx = ctx.applicationContext
        workers.execute {
            if (fastScrolling || gen != generation.get() || iv.tag != key) return@execute
            val bmp = decodeOrFetch(appCtx, key, mode, uri, path, targetSize) ?: return@execute
            if (iv.tag != key) return@execute
            iv.post {
                if (iv.tag == key) iv.setImageBitmap(bmp)
            }
        }
    }

    fun prefetch(ctx: Context, items: List<ThumbPrefetchItem>, replaceQueue: Boolean = false) {
        if (fastScrolling || items.isEmpty()) return
        if (replaceQueue) {
            prefetchGen.incrementAndGet()
            prefetchQueue.clear()
        }
        val gen = generation.get()
        val pGen = prefetchGen.get()
        val appCtx = ctx.applicationContext
        for (it in items) {
            if (l1Cache.get(l1Key(it.key, it.targetSize)) != null) continue
            prefetchExec.execute {
                if (fastScrolling || gen != generation.get() || pGen != prefetchGen.get()) return@execute
                decodeOrFetch(appCtx, it.key, it.mode, it.uri, it.path, it.targetSize)
            }
        }
    }

    fun startWarmup(items: List<Pair<String, String>>) {
        cancelWarmup()
        if (items.isEmpty()) return
        val wGen = warmGen.get()
        warmExec.execute {
            val prevPri = Thread.currentThread().priority
            Thread.currentThread().priority = Thread.MIN_PRIORITY
            try {
                val sb = StringBuilder(8192)
                var count = 0
                for ((key, path) in items) {
                    if (wGen != warmGen.get()) return@execute
                    sb.append(escParam(key)).append('\u0001').append(escParam(path)).append('\u0002')
                    count++
                    if (count >= 200) {
                        FmCore.thumbWarmBatch(sb.toString(), 112)
                        sb.setLength(0)
                        count = 0
                    }
                }
                if (count > 0 && wGen == warmGen.get()) {
                    FmCore.thumbWarmBatch(sb.toString(), 112)
                }
            } finally {
                Thread.currentThread().priority = prevPri
            }
        }
    }

    fun cancelWarmup() {
        warmGen.incrementAndGet()
        FmCore.thumbWarmCancel()
    }

    private fun escParam(s: String): String =
        s.replace("%", "%25")
            .replace("\u0001", "%01")
            .replace("\u0002", "%02")
            .replace("\n", "%0A")
            .replace("\r", "%0D")

    private fun decodeOrFetch(
        appCtx: Context,
        key: String,
        mode: Int,
        uri: Uri?,
        path: String?,
        targetSize: Int
    ): Bitmap? {
        val mk = l1Key(key, targetSize)
        l1Cache.get(mk)?.let { return it }

        // L2: Rust single-file lock-free thumb pack
        val packBytes = FmCore.thumbGet(key)
        if (packBytes != null && packBytes.isNotEmpty()) {
            decodeBytesSampled(packBytes, targetSize)?.let { bmp ->
                l1Cache.put(mk, bmp)
                return bmp
            }
        }

        // Fast EXIF embedded thumb extraction for images
        if (mode == MediaBrowserActivity.M_IMAGES && path != null) {
            val exifBytes = FmCore.extractExifThumb(path)
            if (exifBytes != null && exifBytes.isNotEmpty()) {
                decodeBytesSampled(exifBytes, targetSize)?.let { bmp ->
                    l1Cache.put(mk, bmp)
                    packWriter.execute { FmCore.thumbPut(key, exifBytes) }
                    return bmp
                }
            }
        }

        // Direct BitmapFactory / Video thumbnail decode
        val decoded = decodeDirect(appCtx, mode, uri, path, targetSize) ?: return null
        l1Cache.put(mk, decoded)
        packWriter.execute {
            try {
                val baos = ByteArrayOutputStream(4096)
                decoded.compress(Bitmap.CompressFormat.JPEG, 75, baos)
                val bytes = baos.toByteArray()
                if (bytes.isNotEmpty()) FmCore.thumbPut(key, bytes)
            } catch (_: Throwable) {
            }
        }
        return decoded
    }

    private fun decodeBytesSampled(bytes: ByteArray, targetSize: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                while (bounds.outWidth / (sample * 2) >= targetSize &&
                    bounds.outHeight / (sample * 2) >= targetSize
                ) {
                    sample *= 2
                }
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeDirect(
        appCtx: Context,
        mode: Int,
        uri: Uri?,
        path: String?,
        targetSize: Int
    ): Bitmap? {
        if (path != null) {
            val f = File(path)
            if (f.canRead()) {
                if (mode == MediaBrowserActivity.M_VIDEOS) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ThumbnailUtils.createVideoThumbnail(f, Size(targetSize, targetSize), null)
                                ?.let { return it }
                        } else {
                            @Suppress("DEPRECATION")
                            ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
                                ?.let { return it }
                        }
                    } catch (_: Throwable) {
                    }
                } else {
                    try {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(path, bounds)
                        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                            var sample = 1
                            while (bounds.outWidth / (sample * 2) >= targetSize &&
                                bounds.outHeight / (sample * 2) >= targetSize
                            ) {
                                sample *= 2
                            }
                            val opts = BitmapFactory.Options().apply {
                                inSampleSize = sample
                                inPreferredConfig = Bitmap.Config.RGB_565
                            }
                            BitmapFactory.decodeFile(path, opts)?.let { return it }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        if (uri != null && Build.VERSION.SDK_INT >= 29) {
            try {
                return appCtx.contentResolver.loadThumbnail(uri, Size(targetSize, targetSize), null)
            } catch (_: Throwable) {
            }
        }
        return null
    }
}
