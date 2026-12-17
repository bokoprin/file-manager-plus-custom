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
    private const val MAX_QUEUE = 200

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
        override fun offer(e: Runnable): Boolean {
            val ok = super.offerFirst(e)
            while (size > MAX_QUEUE) {
                super.pollLast()
            }
            return ok
        }

        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean {
            val ok = super.offerFirst(e, timeout, unit)
            while (size > MAX_QUEUE) {
                super.pollLast()
            }
            return ok
        }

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
    private val warmExec = Executors.newFixedThreadPool(4)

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
        targetSize: Int = 192,
        forceDiskDecode: Boolean = false
    ) {
        val mk = l1Key(key, targetSize)
        val cached = l1Cache.get(mk) ?: if (targetSize <= 128) l1Cache.get("L:$key") else null
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(if (mode == MediaBrowserActivity.M_VIDEOS) R.drawable.ic_video else R.drawable.ic_image)

        val packOnly = fastScrolling && !forceDiskDecode
        if (packOnly && !FmCore.thumbHas(key)) {
            return
        }

        val gen = generation.get()
        val appCtx = ctx.applicationContext
        workers.execute {
            if (gen != generation.get() || iv.tag != key) return@execute
            if (packOnly && fastScrolling) {
                val bmp = decodePackOnly(key, targetSize) ?: return@execute
                if (iv.tag != key) return@execute
                iv.post {
                    if (iv.tag == key) iv.setImageBitmap(bmp)
                }
                return@execute
            }
            if (!forceDiskDecode && fastScrolling) return@execute
            val bmp = decodeOrFetch(appCtx, key, mode, uri, path, targetSize) ?: return@execute
            if (iv.tag != key) return@execute
            iv.post {
                if (iv.tag == key) iv.setImageBitmap(bmp)
            }
        }
    }

    private fun decodePackOnly(key: String, targetSize: Int): Bitmap? {
        val mk = l1Key(key, targetSize)
        l1Cache.get(mk)?.let { return it }
        val packBytes = FmCore.thumbGet(key) ?: return null
        if (packBytes.isEmpty()) return null
        return decodePackBytes(packBytes, targetSize)?.also { l1Cache.put(mk, it) }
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
        val nWorkers = 4
        val chunkSize = (items.size + nWorkers - 1) / nWorkers
        for (start in items.indices step chunkSize) {
            val end = (start + chunkSize).coerceAtMost(items.size)
            val slice = items.subList(start, end)
            warmExec.execute {
                val prevPri = Thread.currentThread().priority
                Thread.currentThread().priority = Thread.MIN_PRIORITY
                try {
                    val baos = ByteArrayOutputStream(8192)
                    for ((key, path) in slice) {
                        if (wGen != warmGen.get()) return@execute
                        if (FmCore.thumbHas(key)) continue
                        val exif = FmCore.extractExifThumb(path)
                        if (exif != null && exif.isNotEmpty()) {
                            FmCore.thumbPut(key, exif)
                            continue
                        }
                        val bmp = decodeFileSimd(path, 224) ?: continue
                        baos.reset()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        bmp.recycle()
                        val bytes = baos.toByteArray()
                        if (bytes.isNotEmpty()) FmCore.thumbPut(key, bytes)
                    }
                } finally {
                    Thread.currentThread().priority = prevPri
                }
            }
        }
    }

    fun cancelWarmup() {
        warmGen.incrementAndGet()
    }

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

        // L2: Rust single-file lock-free thumb pack (1-pass decode)
        val packBytes = FmCore.thumbGet(key)
        if (packBytes != null && packBytes.isNotEmpty()) {
            decodePackBytes(packBytes, targetSize)?.let { bmp ->
                l1Cache.put(mk, bmp)
                return bmp
            }
        }

        // Fast EXIF embedded thumb extraction for images
        if (mode == MediaBrowserActivity.M_IMAGES && path != null) {
            val exifBytes = FmCore.extractExifThumb(path)
            if (exifBytes != null && exifBytes.isNotEmpty()) {
                decodePackBytes(exifBytes, targetSize)?.let { bmp ->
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
                val baos = ByteArrayOutputStream(8192)
                decoded.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                val bytes = baos.toByteArray()
                if (bytes.isNotEmpty()) FmCore.thumbPut(key, bytes)
            } catch (_: Throwable) {
            }
        }
        return decoded
    }

    private fun decodePackBytes(bytes: ByteArray, targetSize: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (targetSize <= 80) 2 else 1
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeFileSimd(path: String, targetSize: Int): Bitmap? {
        val f = File(path)
        if (!f.canRead()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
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
            BitmapFactory.decodeFile(path, opts)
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
            if (mode == MediaBrowserActivity.M_VIDEOS) {
                val f = File(path)
                if (f.canRead()) {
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
                }
            } else {
                decodeFileSimd(path, targetSize)?.let { return it }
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
