package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ThumbPrefetchItem(
    val key: String,
    val mode: Int,
    val uri: Uri?,
    val path: String?,
    val targetSize: Int = 192
)

object ThumbEngine {
    private const val MAX_QUEUE = 1024
    private const val ULTRA_DIM = 32
    private const val ULTRA_BYTES = ULTRA_DIM * ULTRA_DIM * 2
    private const val MICRO_DIM = 64
    private const val MICRO_BYTES = MICRO_DIM * MICRO_DIM * 2

    private interface DiscardableTask : Runnable {
        fun onDiscard()
    }

    private val microPool = ArrayDeque<Bitmap>(64)
    private val ultraScratchBmp = ThreadLocal.withInitial {
        Bitmap.createBitmap(ULTRA_DIM, ULTRA_DIM, Bitmap.Config.RGB_565)
    }
    private val ultraScratchCanvas = ThreadLocal<Canvas>()
    private val ultraScratchBuf = ThreadLocal.withInitial { ByteArray(ULTRA_BYTES) }
    private val ultraScratchBufWrap = ThreadLocal<ByteBuffer>()
    private val microScratchBmp = ThreadLocal.withInitial {
        Bitmap.createBitmap(MICRO_DIM, MICRO_DIM, Bitmap.Config.RGB_565)
    }
    private val microScratchCanvas = ThreadLocal<Canvas>()
    private val microScratchBuf = ThreadLocal.withInitial { ByteArray(MICRO_BYTES) }
    private val microScratchBufWrap = ThreadLocal<ByteBuffer>()
    private val thumbPaint: Paint by lazy { Paint(Paint.FILTER_BITMAP_FLAG) }
    private val ultraRect: Rect by lazy { Rect(0, 0, ULTRA_DIM, ULTRA_DIM) }
    private val microRect: Rect by lazy { Rect(0, 0, MICRO_DIM, MICRO_DIM) }
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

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
                (super.pollLast() as? DiscardableTask)?.onDiscard()
            }
            return ok
        }

        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean {
            val ok = super.offerFirst(e, timeout, unit)
            while (size > MAX_QUEUE) {
                (super.pollLast() as? DiscardableTask)?.onDiscard()
            }
            return ok
        }

        override fun take(): Runnable = super.takeFirst()
        override fun poll(): Runnable? = super.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): Runnable? = super.pollFirst(timeout, unit)

        override fun clear() {
            while (true) {
                val r = super.pollFirst() ?: break
                (r as? DiscardableTask)?.onDiscard()
            }
        }
    }

    private val workers: ThreadPoolExecutor by lazy {
        val n = Runtime.getRuntime().availableProcessors().coerceIn(4, 8)
        ThreadPoolExecutor(n, n, 30L, TimeUnit.SECONDS, lifoQueue)
    }

    private val prefetchQueue = LinkedBlockingDeque<Runnable>()
    private val prefetchExec = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, prefetchQueue)
    private val prefetchInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val packWriter = Executors.newSingleThreadExecutor()
    private val warmExec = Executors.newFixedThreadPool(4)
    private val exifMissStreak = AtomicInteger(0)
    private val exifProbeCounter = AtomicInteger(0)
    private val MAX_PREFETCH_QUEUE = 256

    private fun shouldTryExif(): Boolean {
        if (exifMissStreak.get() < 12) return true
        return (exifProbeCounter.incrementAndGet() and 127) == 0
    }

    @Volatile
    private var fastScrolling = false
    val isScrolling = AtomicBoolean(false)
    private val clearScrollingRunnable = Runnable {
        isScrolling.set(false)
        FmCore.thumbSetWarmPaused(false)
    }
    private val generation = AtomicInteger(0)
    private val prefetchGen = AtomicInteger(0)
    private val warmGen = AtomicInteger(0)

    fun mediaKey(mode: Int, id: Long, path: String?, name: String): String =
        "m:$mode:$id:${path ?: name}"

    fun mediaKey(mode: Int, row: MediaRow): String =
        "v3:$mode:${row.id}:${row.mtime}:${row.size}:${row.path ?: row.name}"

    fun fnv1a64(s: String): Long {
        var h = -3750763034362895579L // 0xcbf29ce484222325UL
        val prime = 1099511628211L    // 0x100000001b3UL
        val len = s.length
        var i = 0
        while (i < len) {
            val c = s[i]
            if (c.code < 0x80) {
                h = h xor (c.code.toLong() and 0xFFL)
                h *= prime
                i++
            } else {
                // Fallback for non-ASCII UTF-8 multi-byte sequences (exact match with toByteArray(UTF_8))
                val rest = s.substring(i).toByteArray(Charsets.UTF_8)
                for (b in rest) {
                    h = h xor (b.toLong() and 0xFFL)
                    h *= prime
                }
                break
            }
        }
        return if (h == 0L) 1L else h
    }

    fun thumbIdentity(mode: Int, row: MediaRow): ThumbIdentity {
        row.cachedThumbIdentity?.let { return it }
        val k = mediaKey(mode, row)
        val id = ThumbIdentity(k, fnv1a64(k))
        row.cachedThumbIdentity = id
        return id
    }

    fun thumbKey(mode: Int, row: MediaRow): String = thumbIdentity(mode, row).key

    fun thumbHash(mode: Int, row: MediaRow): Long = thumbIdentity(mode, row).hash

    fun setScrolling(scrolling: Boolean) {
        if (scrolling) {
            mainHandler.removeCallbacks(clearScrollingRunnable)
            isScrolling.set(true)
            FmCore.thumbSetWarmPaused(true)
        } else {
            mainHandler.removeCallbacks(clearScrollingRunnable)
            mainHandler.postDelayed(clearScrollingRunnable, 500L)
        }
    }

    fun resetScrollingState() {
        mainHandler.removeCallbacks(clearScrollingRunnable)
        fastScrolling = false
        isScrolling.set(false)
        FmCore.thumbSetWarmPaused(false)
    }

    private fun bucketFor(targetSize: Int): String = when {
        targetSize <= 80 -> "S"
        targetSize <= 128 -> "M"
        else -> "L"
    }

    private fun l1Key(key: String, targetSize: Int): String = "${bucketFor(targetSize)}:$key"

    fun getCached(key: String): Bitmap? =
        l1Cache.get("L:$key") ?: l1Cache.get("M:$key") ?: l1Cache.get("S:$key")

    fun getCachedAtLeast(key: String, minTargetSize: Int): Bitmap? = when {
        minTargetSize > 128 -> l1Cache.get("L:$key")
        minTargetSize > 80 -> l1Cache.get("L:$key") ?: l1Cache.get("M:$key")
        else -> getCached(key)
    }

    fun getCachedOrMicroSync(key: String): Bitmap? =
        getCached(key) ?: decodeMicroOnly(key)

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
        iv.setImageDrawable(null)

        val packOnly = fastScrolling && !forceDiskDecode
        if (packOnly && targetSize > 80 && !FmCore.thumbHas(key)) {
            return
        }

        val gen = generation.get()
        val appCtx = ctx.applicationContext
        workers.execute {
            if (gen != generation.get() || iv.tag != key) return@execute
            if (targetSize <= 80) {
                val micro = decodeMicroOnly(key)
                if (micro != null) {
                    if (iv.tag == key) iv.post { if (iv.tag == key) iv.setImageBitmap(micro) }
                    return@execute
                }
            }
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

    private fun acquireMicroBitmap(): Bitmap {
        synchronized(microPool) {
            while (microPool.isNotEmpty()) {
                val b = microPool.removeLast()
                if (!b.isRecycled && b.isMutable) return b
            }
        }
        return Bitmap.createBitmap(MICRO_DIM, MICRO_DIM, Bitmap.Config.RGB_565)
    }

    private fun decodeMicroOnly(key: String): Bitmap? {
        val bmp = acquireMicroBitmap()
        if (FmCore.microGetIntoBitmap(fnv1a64(key), bmp)) {
            l1Cache.put("S:$key", bmp)
            return bmp
        }
        synchronized(microPool) {
            if (microPool.size < 64) microPool.addLast(bmp)
        }
        return null
    }

    private val cropRectLocal = ThreadLocal.withInitial { Rect() }

    const val SAVE_ULTRA_OK = 1
    const val SAVE_MICRO_OK = 2
    const val PREFETCH_OK = 1
    const val PREFETCH_FAILED = 0
    const val PREFETCH_DISCARDED = -1

    private fun saveUltraAndMicroFlags(hash: Long, src: Bitmap): Int {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return 0
        return try {
            val side = minOf(src.width, src.height)
            val sx = (src.width - side) / 2
            val sy = (src.height - side) / 2
            val crop = cropRectLocal.get()!!.apply { set(sx, sy, sx + side, sy + side) }

            var flags = 0
            val uBmp = ultraScratchBmp.get()
            val uBuf = ultraScratchBuf.get()
            val needClear = src.hasAlpha()
            if (uBmp != null && uBuf != null) {
                val uCanvas = ultraScratchCanvas.get() ?: Canvas(uBmp).also { ultraScratchCanvas.set(it) }
                val uWrap = ultraScratchBufWrap.get() ?: ByteBuffer.wrap(uBuf).also { ultraScratchBufWrap.set(it) }
                if (needClear) uCanvas.drawColor(Color.BLACK)
                uCanvas.drawBitmap(src, crop, ultraRect, thumbPaint)
                uWrap.clear()
                uBmp.copyPixelsToBuffer(uWrap)
                if (FmCore.ultraPutHash(hash, uBuf)) flags = flags or SAVE_ULTRA_OK
            }

            val mBmp = microScratchBmp.get()
            val mBuf = microScratchBuf.get()
            if (mBmp != null && mBuf != null) {
                val mCanvas = microScratchCanvas.get() ?: Canvas(mBmp).also { microScratchCanvas.set(it) }
                val mWrap = microScratchBufWrap.get() ?: ByteBuffer.wrap(mBuf).also { microScratchBufWrap.set(it) }
                if (needClear) mCanvas.drawColor(Color.BLACK)
                mCanvas.drawBitmap(src, crop, microRect, thumbPaint)
                mWrap.clear()
                mBmp.copyPixelsToBuffer(mWrap)
                if (FmCore.microPutHash(hash, mBuf)) flags = flags or SAVE_MICRO_OK
            }
            flags
        } catch (_: Throwable) {
            0
        }
    }

    private fun saveUltraAndMicro(hash: Long, src: Bitmap): Boolean =
        saveUltraAndMicroFlags(hash, src) != 0

    private fun saveMicroIfNeeded(key: String, src: Bitmap): Boolean =
        saveUltraAndMicro(fnv1a64(key), src)

    fun decodeAndCacheForAtlas(
        appCtx: Context,
        mode: Int,
        row: MediaRow,
        allowDuringFastScroll: Boolean = false,
        onDone: (saveFlags: Int, fallbackBmp: Bitmap?, discarded: Boolean) -> Unit
    ) {
        val id = thumbIdentity(mode, row)
        val key = id.key
        val hash = id.hash
        val uri = row.cachedUri ?: (if (row.id >= 0) Media.uriFor(row.id, mode).also { row.cachedUri = it } else null)
        workers.execute(object : DiscardableTask {
            @Volatile
            private var doneCalled = false

            override fun onDiscard() {
                if (!doneCalled) {
                    doneCalled = true
                    onDone(0, null, true)
                }
            }

            private fun handleDecoded(src: Bitmap): Pair<Int, Bitmap?> {
                val flags = saveUltraAndMicroFlags(hash, src)
                return if (flags == 0) {
                    // H-05: 両方の永続化に失敗しても RAM に残し、呼び出し元（GL等）へ直接供給する
                    l1Cache.put(l1Key(key, MICRO_DIM), src)
                    0 to src
                } else {
                    src.recycle()
                    flags to null
                }
            }

            override fun run() {
                var saveFlags = 0
                var fallbackBmp: Bitmap? = null
                try {
                    if (fastScrolling && !allowDuringFastScroll) {
                        doneCalled = true
                        onDone(0, null, true)
                        return
                    }
                    if ((FmCore.thumbCacheFlags(hash) and 3) == 3) {
                        saveFlags = SAVE_ULTRA_OK or SAVE_MICRO_OK
                        return
                    }
                    val packBytes = FmCore.thumbGet(key)
                    if (packBytes != null && packBytes.isNotEmpty()) {
                        val bmp = decodePackBytes(packBytes, MICRO_DIM)
                        if (bmp != null) {
                            val res = handleDecoded(bmp)
                            saveFlags = res.first
                            fallbackBmp = res.second
                            return
                        }
                    }
                    if (mode == MediaBrowserActivity.M_IMAGES && row.path != null && shouldTryExif()) {
                        val exifBytes = FmCore.extractExifThumb(row.path)
                        val decoded = if (exifBytes != null && exifBytes.isNotEmpty()) {
                            decodePackBytes(exifBytes, MICRO_DIM)
                        } else {
                            null
                        }
                        if (decoded != null) {
                            exifMissStreak.set(0)
                            exifProbeCounter.set(0)
                            val oriented = applyExifIfNeeded(row.path, decoded)
                            val res = handleDecoded(oriented)
                            saveFlags = res.first
                            fallbackBmp = res.second
                            return
                        }
                        exifMissStreak.updateAndGet { minOf(it + 1, 12) }
                    }
                    val bmp = decodeDirect(appCtx, mode, uri, row.path, MICRO_DIM)
                    if (bmp != null) {
                        val res = handleDecoded(bmp)
                        saveFlags = res.first
                        fallbackBmp = res.second
                    }
                } catch (_: Throwable) {
                } finally {
                    if (!doneCalled) {
                        doneCalled = true
                        onDone(saveFlags, fallbackBmp, false)
                    }
                }
            }
        })
    }

    fun clearAllCaches() {
        cancelWarmup()
        clearPending()
        exifMissStreak.set(0)
        exifProbeCounter.set(0)
        l1Cache.evictAll()
        synchronized(microPool) { microPool.clear() }
        FmCore.thumbCacheClear()
        MediaCache.invalidateAll()
    }

    private fun decodePackOnly(key: String, targetSize: Int): Bitmap? {
        val mk = l1Key(key, targetSize)
        l1Cache.get(mk)?.let { return it }
        val packBytes = FmCore.thumbGet(key) ?: return null
        if (packBytes.isEmpty()) return null
        return decodePackBytes(packBytes, targetSize)?.also { bmp ->
            l1Cache.put(mk, bmp)
            val h = fnv1a64(key)
            packWriter.execute { saveUltraAndMicro(h, bmp) }
        }
    }

    fun prefetch(
        ctx: Context,
        items: List<ThumbPrefetchItem>,
        replaceQueue: Boolean = false,
        onItemDone: ((key: String, status: Int) -> Unit)? = null
    ) {
        if (fastScrolling || items.isEmpty()) return
        if (replaceQueue) {
            prefetchGen.incrementAndGet()
            prefetchQueue.clear()
            prefetchInFlight.clear()
        }
        val gen = generation.get()
        val pGen = prefetchGen.get()
        val appCtx = ctx.applicationContext
        for (it in items) {
            val mk = l1Key(it.key, it.targetSize)
            if (l1Cache.get(mk) != null) continue
            if (prefetchQueue.size >= MAX_PREFETCH_QUEUE) break
            if (!prefetchInFlight.add(mk)) continue
            prefetchExec.execute {
                var status = PREFETCH_DISCARDED
                try {
                    if (fastScrolling || gen != generation.get() || pGen != prefetchGen.get()) {
                        status = PREFETCH_DISCARDED
                        return@execute
                    }
                    status = if (decodeOrFetch(appCtx, it.key, it.mode, it.uri, it.path, it.targetSize) != null) {
                        PREFETCH_OK
                    } else {
                        PREFETCH_FAILED
                    }
                } catch (_: Throwable) {
                    status = PREFETCH_FAILED
                } finally {
                    prefetchInFlight.remove(mk)
                    onItemDone?.invoke(it.key, status)
                }
            }
        }
    }

    fun startWarmupRows(mode: Int, rows: List<MediaRow>) {
        cancelWarmup()
        if (rows.isEmpty()) return
        val wGen = warmGen.get()
        val rustGen = FmCore.thumbWarmGeneration()
        val nWorkers = 4.coerceAtMost(rows.size)
        val sliceSize = (rows.size + nWorkers - 1) / nWorkers
        for (start in rows.indices step sliceSize) {
            val end = (start + sliceSize).coerceAtMost(rows.size)
            val slice = rows.subList(start, end)
            warmExec.execute {
                val prevPri = Thread.currentThread().priority
                Thread.currentThread().priority = Thread.MIN_PRIORITY
                try {
                    val sb = StringBuilder(8192)
                    val chunkCap = 256
                    val chunkHashes = LongArray(chunkCap)
                    var zeroHitChunks = 0
                    var chunkNo = 0
                    var idx = 0
                    while (idx < slice.size && wGen == warmGen.get()) {
                        val cEnd = (idx + chunkCap).coerceAtMost(slice.size)
                        val tryExif = zeroHitChunks < 2 || (chunkNo and 7) == 0
                        sb.setLength(0)
                        var exifTodo = 0
                        for (j in idx until cEnd) {
                            if (wGen != warmGen.get()) return@execute
                            val row = slice[j]
                            val path = row.path
                            if (path == null) {
                                chunkHashes[j - idx] = 0L
                                continue
                            }
                            val h = thumbHash(mode, row)
                            chunkHashes[j - idx] = h
                            if (tryExif && (FmCore.thumbCacheFlags(h) and 3) != 3) {
                                sb.append(h).append('\u0001').append(path).append('\u0002')
                                exifTodo++
                            }
                        }
                        if (tryExif && exifTodo > 0 && wGen == warmGen.get()) {
                            while (isScrolling.get() && wGen == warmGen.get()) {
                                Thread.sleep(80)
                            }
                            if (wGen != warmGen.get()) return@execute
                            val hits = FmCore.thumbWarmExifBatchGen(sb.toString(), rustGen)
                            when {
                                hits > 0 -> zeroHitChunks = 0
                                exifTodo >= 32 -> zeroHitChunks++
                            }
                        }
                        chunkNo++
                        for (j in idx until cEnd) {
                            while (isScrolling.get() && wGen == warmGen.get()) {
                                Thread.sleep(80)
                            }
                            if (wGen != warmGen.get()) return@execute
                            val h = chunkHashes[j - idx]
                            if (h == 0L) continue
                            val path = slice[j].path ?: continue
                            if ((FmCore.thumbCacheFlags(h) and 3) == 3) continue
                            val bmp = decodeFileSimd(path, 128) ?: continue
                            saveUltraAndMicro(h, bmp)
                            bmp.recycle()
                        }
                        FmCore.thumbFlush()
                        idx = cEnd
                    }
                } finally {
                    Thread.currentThread().priority = prevPri
                }
            }
        }
    }

    fun startWarmup(items: List<Pair<String, String>>) {
        cancelWarmup()
        if (items.isEmpty()) return
        val wGen = warmGen.get()
        val rustGen = FmCore.thumbWarmGeneration()
        val nWorkers = 4.coerceAtMost(items.size)
        val sliceSize = (items.size + nWorkers - 1) / nWorkers
        for (start in items.indices step sliceSize) {
            val end = (start + sliceSize).coerceAtMost(items.size)
            val slice = items.subList(start, end)
            warmExec.execute {
                val prevPri = Thread.currentThread().priority
                Thread.currentThread().priority = Thread.MIN_PRIORITY
                try {
                    val sb = StringBuilder(8192)
                    val chunkCap = 256
                    val chunkHashes = LongArray(chunkCap)
                    var zeroHitChunks = 0
                    var chunkNo = 0
                    var idx = 0
                    while (idx < slice.size && wGen == warmGen.get()) {
                        val cEnd = (idx + chunkCap).coerceAtMost(slice.size)
                        val tryExif = zeroHitChunks < 2 || (chunkNo and 7) == 0
                        sb.setLength(0)
                        var exifTodo = 0
                        for (j in idx until cEnd) {
                            if (wGen != warmGen.get()) return@execute
                            val (key, path) = slice[j]
                            val h = fnv1a64(key)
                            chunkHashes[j - idx] = h
                            if (tryExif && (FmCore.thumbCacheFlags(h) and 3) != 3) {
                                sb.append(h).append('\u0001').append(path).append('\u0002')
                                exifTodo++
                            }
                        }
                        if (tryExif && exifTodo > 0 && wGen == warmGen.get()) {
                            while (isScrolling.get() && wGen == warmGen.get()) {
                                Thread.sleep(80)
                            }
                            if (wGen != warmGen.get()) return@execute
                            val hits = FmCore.thumbWarmExifBatchGen(sb.toString(), rustGen)
                            when {
                                hits > 0 -> zeroHitChunks = 0
                                exifTodo >= 32 -> zeroHitChunks++
                            }
                        }
                        chunkNo++
                        for (j in idx until cEnd) {
                            while (isScrolling.get() && wGen == warmGen.get()) {
                                Thread.sleep(80)
                            }
                            if (wGen != warmGen.get()) return@execute
                            val h = chunkHashes[j - idx]
                            val path = slice[j].second
                            if ((FmCore.thumbCacheFlags(h) and 3) == 3) continue
                            val bmp = decodeFileSimd(path, 128) ?: continue
                            saveUltraAndMicro(h, bmp)
                            bmp.recycle()
                        }
                        FmCore.thumbFlush()
                        idx = cEnd
                    }
                } finally {
                    Thread.currentThread().priority = prevPri
                }
            }
        }
    }

    fun cancelWarmup() {
        warmGen.incrementAndGet()
        FmCore.thumbWarmCancel()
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

        if (targetSize <= 80) {
            decodeMicroOnly(key)?.let { return it }
        }

        // L2: Rust single-file lock-free thumb pack (1-pass decode)
        val packBytes = FmCore.thumbGet(key)
        if (packBytes != null && packBytes.isNotEmpty()) {
            decodePackBytes(packBytes, targetSize)?.let { bmp ->
                l1Cache.put(mk, bmp)
                if (targetSize <= 80) packWriter.execute { saveMicroIfNeeded(key, bmp) }
                return bmp
            }
        }

        // Fast EXIF embedded thumb extraction for images
        if (mode == MediaBrowserActivity.M_IMAGES && path != null) {
            val exifBytes = FmCore.extractExifThumb(path)
            if (exifBytes != null && exifBytes.isNotEmpty()) {
                decodePackBytes(exifBytes, targetSize)?.let { bmp ->
                    l1Cache.put(mk, bmp)
                    packWriter.execute {
                        FmCore.thumbPut(key, exifBytes)
                        saveMicroIfNeeded(key, bmp)
                    }
                    return bmp
                }
            }
        }

        // Direct BitmapFactory / Video thumbnail decode
        val decoded = decodeDirect(appCtx, mode, uri, path, targetSize) ?: return null
        l1Cache.put(mk, decoded)
        packWriter.execute {
            try {
                saveMicroIfNeeded(key, decoded)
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
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while ((bounds.outWidth / (sample * 2) >= targetSize &&
                    bounds.outHeight / (sample * 2) >= targetSize) ||
                bounds.outWidth / sample > 2048 ||
                bounds.outHeight / sample > 2048
            ) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = BitmapFactory.decodeFile(path, opts) ?: return null
            applyExifIfNeeded(path, raw)
        } catch (_: Throwable) {
            null
        }
    }

    private val exifHeaderScratch = ThreadLocal.withInitial { ByteArray(16384) }

    private fun mayHaveExif(path: String): Boolean {
        val ext = File(path).extension.lowercase()
        return when (ext) {
            "jpg", "jpeg", "jpe" -> jpegMayHaveExif(path)
            "gif", "bmp" -> false
            else -> true
        }
    }

    private fun jpegMayHaveExif(path: String): Boolean {
        return try {
            val buf = exifHeaderScratch.get()!!
            var n = 0
            java.io.FileInputStream(path).use { fis ->
                while (n < buf.size) {
                    val r = fis.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
            }
            if (n < 4 || (buf[0].toInt() and 0xFF) != 0xFF || (buf[1].toInt() and 0xFF) != 0xD8) {
                return false
            }
            var i = 2
            while (i + 4 <= n) {
                if ((buf[i].toInt() and 0xFF) != 0xFF) return false
                val marker = buf[i + 1].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) return false
                if (marker == 0x00 || marker in 0xD0..0xD7) {
                    i += 2
                    continue
                }
                val segLen = ((buf[i + 2].toInt() and 0xFF) shl 8) or (buf[i + 3].toInt() and 0xFF)
                if (segLen < 2) return false
                if (marker == 0xE1 && i + 10 <= n &&
                    buf[i + 4] == 'E'.code.toByte() && buf[i + 5] == 'x'.code.toByte() &&
                    buf[i + 6] == 'i'.code.toByte() && buf[i + 7] == 'f'.code.toByte() &&
                    buf[i + 8].toInt() == 0 && buf[i + 9].toInt() == 0
                ) {
                    return true
                }
                val next = i + 2 + segLen
                if (next + 4 > n) return true
                i = next
            }
            false
        } catch (_: Throwable) {
            true
        }
    }

    private fun applyExifOrientation(ori: Int, bmp: Bitmap): Bitmap {
        val m = Matrix()
        when (ori) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(270f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
            else -> return bmp
        }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }

    internal fun applyExifIfNeeded(path: String, bmp: Bitmap): Bitmap {
        if (!mayHaveExif(path)) return bmp
        return try {
            val exif = ExifInterface(path)
            val ori = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            applyExifOrientation(ori, bmp)
        } catch (_: Throwable) {
            bmp
        }
    }

    internal fun applyExifFromUri(ctx: Context, uri: Uri, bmp: Bitmap): Bitmap {
        return try {
            val ori = ctx.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
            applyExifOrientation(ori, bmp)
        } catch (_: Throwable) {
            bmp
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
