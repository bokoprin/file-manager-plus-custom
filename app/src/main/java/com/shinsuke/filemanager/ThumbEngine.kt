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
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ThumbPrefetchItem(
    val key: String,
    val mode: Int,
    val uri: Uri?,
    val path: String?
)

object ThumbEngine {
    private const val THUMB_SIZE = 200

    private val l1SizeBytes: Int by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val targetBytes = (maxKb / 6) * 1024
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

    @Volatile
    private var fastScrolling = false
    private val generation = AtomicInteger(0)
    private val prefetchGen = AtomicInteger(0)

    fun mediaKey(mode: Int, id: Long, path: String?, name: String): String =
        "m:$mode:$id:${path ?: name}"

    fun getCached(key: String): Bitmap? = l1Cache.get(key)

    @Volatile
    private var diskDir: File? = null

    private val diskWriter = Executors.newSingleThreadExecutor()

    private fun ensureDiskDir(ctx: Context): File {
        diskDir?.let { return it }
        val dir = File(ctx.applicationContext.cacheDir, "thumbs")
        if (!dir.exists()) dir.mkdirs()
        diskDir = dir
        return dir
    }

    private fun diskFileFor(ctx: Context, key: String): File {
        val md = MessageDigest.getInstance("SHA-1")
        val digest = md.digest(key.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2 + 4)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        sb.append(".jpg")
        return File(ensureDiskDir(ctx), sb.toString())
    }

    fun setFastScrolling(fast: Boolean) {
        fastScrolling = fast
        if (fast) clearPending()
    }

    fun clearPending() {
        generation.incrementAndGet()
        lifoQueue.clear()
    }

    fun load(ctx: Context, key: String, mode: Int, iv: ImageView, uri: Uri?, path: String?) {
        val cached = l1Cache.get(key)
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
            val bmp = decodeOrFetch(appCtx, key, mode, uri, path) ?: return@execute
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
            if (l1Cache.get(it.key) != null) continue
            prefetchExec.execute {
                if (fastScrolling || gen != generation.get() || pGen != prefetchGen.get()) return@execute
                decodeOrFetch(appCtx, it.key, it.mode, it.uri, it.path)
            }
        }
    }

    private fun decodeOrFetch(
        appCtx: Context,
        key: String,
        mode: Int,
        uri: Uri?,
        path: String?
    ): Bitmap? {
        l1Cache.get(key)?.let { return it }

        // L2 disk cache
        val df = try {
            diskFileFor(appCtx, key)
        } catch (_: Throwable) {
            null
        }
        if (df != null && df.exists()) {
            try {
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFile(df.absolutePath, opts)?.let { bmp ->
                    l1Cache.put(key, bmp)
                    return bmp
                }
            } catch (_: Throwable) {
            }
        }

        // Zero-IPC direct file decode
        val decoded = decodeDirect(appCtx, mode, uri, path) ?: return null
        l1Cache.put(key, decoded)
        if (df != null) {
            diskWriter.execute {
                if (!df.exists()) {
                    try {
                        FileOutputStream(df).use { out ->
                            decoded.compress(Bitmap.CompressFormat.JPEG, 78, out)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return decoded
    }

    private fun decodeDirect(appCtx: Context, mode: Int, uri: Uri?, path: String?): Bitmap? {
        if (path != null) {
            val f = File(path)
            if (f.canRead()) {
                if (mode == MediaBrowserActivity.M_VIDEOS) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ThumbnailUtils.createVideoThumbnail(f, Size(THUMB_SIZE, THUMB_SIZE), null)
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
                            while (bounds.outWidth / (sample * 2) >= THUMB_SIZE &&
                                bounds.outHeight / (sample * 2) >= THUMB_SIZE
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

        // Fallback to MediaStore loadThumbnail only if direct decode was unavailable
        if (uri != null && Build.VERSION.SDK_INT >= 29) {
            try {
                return appCtx.contentResolver.loadThumbnail(uri, Size(THUMB_SIZE, THUMB_SIZE), null)
            } catch (_: Throwable) {
            }
        }
        return null
    }
}
