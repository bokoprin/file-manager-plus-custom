package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.OverScroller
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

class GlMediaGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs), FastScrollTarget {

    private enum class GlState { INIT, READY, FAILED }

    private data class VisibleWindow(
        val firstIdx: Int,
        val lastIdx: Int,
        val gen: Int,
        val highSpeed: Boolean,
        val dir: Int,
        val seq: Int
    )

    private class UploadJob {
        var tileDim = 0
        var count = 0
        var nextIndex = 0
        var epoch = 0
        var seq = 0
        val layers = IntArray(BATCH_MAX)
        val hashes = LongArray(BATCH_MAX)
        val hitMask = ByteArray(BATCH_MAX)
        val buf: ByteBuffer = ByteBuffer
            .allocateDirect(BATCH_MAX * MICRO_DIM * MICRO_DIM * 2)
            .order(ByteOrder.nativeOrder())
    }

    private class LayerPool(private var capacity: Int) {
        private var slotToHash = LongArray(capacity)
        private var inFlight = BooleanArray(capacity)
        private var freeStack = IntArray(capacity)
        private var freeTop = 0
        private val hashToLayer = ConcurrentHashMap<Long, Int>(capacity)
        private val pendingLayers = ConcurrentHashMap<Long, Int>(capacity)
        private var cursor = 0
        private var poolEpoch = 0

        init {
            resetFreeStack()
        }

        private fun resetFreeStack() {
            freeTop = capacity
            for (i in 0 until capacity) {
                freeStack[i] = capacity - 1 - i
            }
        }

        @Synchronized
        fun setCapacity(newCap: Int, newEpoch: Int) {
            poolEpoch = newEpoch
            capacity = newCap.coerceAtLeast(1)
            if (slotToHash.size != capacity) {
                slotToHash = LongArray(capacity)
                inFlight = BooleanArray(capacity)
                freeStack = IntArray(capacity)
            } else {
                slotToHash.fill(0L)
                inFlight.fill(false)
            }
            hashToLayer.clear()
            pendingLayers.clear()
            resetFreeStack()
            cursor = 0
        }

        @Synchronized
        fun clear() {
            poolEpoch++
            hashToLayer.clear()
            pendingLayers.clear()
            slotToHash.fill(0L)
            inFlight.fill(false)
            resetFreeStack()
            cursor = 0
        }

        fun lookup(hash: Long): Int = hashToLayer[hash] ?: -1

        fun contains(hash: Long): Boolean = hashToLayer.containsKey(hash)

        fun isPending(hash: Long): Boolean = pendingLayers.containsKey(hash)

        @Synchronized
        fun reserveLayers(expectedEpoch: Int, count: Int, outLayers: IntArray): Int {
            if (expectedEpoch != poolEpoch) return 0
            var filled = 0
            while (filled < count && freeTop > 0) {
                val s = freeStack[--freeTop]
                if (slotToHash[s] == 0L && !inFlight[s]) {
                    inFlight[s] = true
                    outLayers[filled++] = s
                }
            }
            var scanned = 0
            while (filled < count && scanned < capacity) {
                val s = cursor
                cursor = (cursor + 1) % capacity
                scanned++
                if (inFlight[s]) continue
                val old = slotToHash[s]
                if (old != 0L) {
                    hashToLayer.remove(old, s)
                    slotToHash[s] = 0L
                }
                inFlight[s] = true
                outLayers[filled++] = s
            }
            return filled
        }

        @Synchronized
        fun reserveAndMarkPending(
            expectedEpoch: Int,
            hashes: LongArray,
            hitMask: ByteArray,
            count: Int,
            outLayers: IntArray,
            tmpLayers: IntArray
        ): Int {
            if (expectedEpoch != poolEpoch) return 0
            var hits = 0
            for (i in 0 until count) {
                if (hitMask[i].toInt() == 0) continue
                val h = hashes[i]
                if (hashToLayer.containsKey(h) || pendingLayers.containsKey(h)) {
                    hitMask[i] = 0
                } else {
                    hits++
                }
            }
            if (hits <= 0) {
                for (i in 0 until count) outLayers[i] = -1
                return 0
            }
            var filled = 0
            while (filled < hits && freeTop > 0) {
                val s = freeStack[--freeTop]
                if (slotToHash[s] == 0L && !inFlight[s]) {
                    inFlight[s] = true
                    tmpLayers[filled++] = s
                }
            }
            var scanned = 0
            while (filled < hits && scanned < capacity) {
                val s = cursor
                cursor = (cursor + 1) % capacity
                scanned++
                if (inFlight[s]) continue
                val old = slotToHash[s]
                if (old != 0L) {
                    hashToLayer.remove(old, s)
                    slotToHash[s] = 0L
                }
                inFlight[s] = true
                tmpLayers[filled++] = s
            }
            if (filled <= 0) {
                for (i in 0 until count) {
                    hitMask[i] = 0
                    outLayers[i] = -1
                }
                return 0
            }
            var li = 0
            for (i in 0 until count) {
                if (hitMask[i].toInt() != 0 && li < filled) {
                    val layer = tmpLayers[li++]
                    outLayers[i] = layer
                    pendingLayers[hashes[i]] = layer
                } else {
                    hitMask[i] = 0
                    outLayers[i] = -1
                }
            }
            return li
        }

        @Synchronized
        fun releaseLayers(expectedEpoch: Int, hashes: LongArray, layers: IntArray, startIndex: Int, count: Int) {
            if (expectedEpoch != poolEpoch) return
            for (i in startIndex until count) {
                val layer = layers[i]
                if (layer in 0 until capacity) {
                    pendingLayers.remove(hashes[i], layer)
                    inFlight[layer] = false
                    if (slotToHash[layer] == 0L && freeTop < capacity) {
                        freeStack[freeTop++] = layer
                    }
                }
            }
        }

        @Synchronized
        fun commitHits(expectedEpoch: Int, hashes: LongArray, layers: IntArray, hitMask: ByteArray, startIndex: Int, count: Int) {
            if (expectedEpoch != poolEpoch) return
            for (i in startIndex until count) {
                val h = hashes[i]
                val layer = layers[i]
                if (layer !in 0 until capacity) continue
                pendingLayers.remove(h, layer)
                inFlight[layer] = false
                if (hitMask[i].toInt() == 0) {
                    if (slotToHash[layer] == 0L && freeTop < capacity) {
                        freeStack[freeTop++] = layer
                    }
                    continue
                }
                val old = slotToHash[layer]
                if (old != 0L) {
                    hashToLayer.remove(old, layer)
                    slotToHash[layer] = 0L
                }
                slotToHash[layer] = h
                hashToLayer[h] = layer
            }
        }
    }

    private companion object {
        const val TAG = "GlMediaGridView"
        const val ULTRA_DIM = 32
        const val ULTRA_LAYERS = 4096
        const val MICRO_DIM = 64
        const val MICRO_LAYERS = 1536
        const val BATCH_MAX = 64
        const val SYNC_BATCH_MAX = 384
        const val SYNC_CHUNK = 16
        const val MAX_UPLOADS_PER_FRAME = 384
        const val UPLOAD_BUDGET_NS = 5_500_000L
        const val MAX_INSTANCES = 512
        const val FLOATS_PER_INSTANCE = 6
    }

    private val density = resources.displayMetrics.density
    private val padH = 2f * density
    private val cellGap = 1f * density

    @Volatile private var entries: List<GridEntry> = emptyList()
    @Volatile private var mode: Int = MediaBrowserActivity.M_IMAGES
    @Volatile private var span: Int = 4
    @Volatile private var selectedKeys: Set<String> = emptySet()

    var onItemClick: ((MediaRow) -> Unit)? = null
    var onItemLongClick: ((MediaRow) -> Unit)? = null
    var onPinchSpanDelta: ((Int) -> Unit)? = null
    var onScrollChanged: (() -> Unit)? = null
    var onGlInitFailed: (() -> Unit)? = null
    @Volatile private var rendererAttached = false
    @Volatile private var glState = GlState.INIT

    @Volatile private var scrollYPos = 0f
    private var scrollDir = 0
    private val scroller = OverScroller(context)
    @Volatile private var highSpeed = false
    @Volatile private var isTouching = false
    @Volatile private var isExternalFast = false
    private val jobsExhausted = AtomicBoolean(false)
    // M-R02: 全体クリアを避け、新たに保存成功したハッシュのみ syncMissSkip から解除する
    private val syncSkipInvalidateQueue = ConcurrentLinkedQueue<Long>()
    // H-R02: 両方の永続化に失敗した Bitmap を保持し、freeJobs 枯渇後・レイヤー追出後も GL へ再供給する
    private val ramFallbackBitmaps = ConcurrentHashMap<Long, Bitmap>()
    private val fastBakeInFlight = AtomicBoolean(false)
    @Volatile private var frameBudgetNs = UPLOAD_BUDGET_NS
    private var isPinching = false
    private var wasMultiTouch = false
    private var pinchScale = 1f
    private var lastMoveTimeNs = 0L

    private val dataGen = AtomicInteger(0)
    private val glEpoch = AtomicInteger(0)
    private val attachGen = AtomicInteger(0)
    private val windowSeq = AtomicInteger(0)
    private val windowRef = AtomicReference<VisibleWindow?>(null)
    private val wakeSem = Semaphore(1)
    private val inFlightDecodes = ConcurrentHashMap<Long, Any>()
    private val failedHashes = ConcurrentHashMap.newKeySet<Long>()

    private val tier0Layers = LayerPool(ULTRA_LAYERS)
    private val tier1Layers = LayerPool(MICRO_LAYERS)
    private val uploadQueue = ConcurrentLinkedQueue<UploadJob>()
    private val freeJobs = ConcurrentLinkedQueue<UploadJob>().apply {
        repeat(16) { add(UploadJob()) }
    }

    private val decodedSinceWake = AtomicInteger(0)
    private val wakeScheduled = AtomicBoolean(false)
    private val renderRequested = AtomicBoolean(false)
    private val wakeRunnable = Runnable {
        wakeScheduled.set(false)
        if (decodedSinceWake.getAndSet(0) > 0) {
            signalLoader()
        }
    }

    private fun requestRenderOnce() {
        if (rendererAttached && renderRequested.compareAndSet(false, true)) {
            requestRender()
        }
    }

    private var loaderThread: Thread? = null

    private fun startLoaderIfNeeded() {
        val myAttachGen = attachGen.get()
        val cur = loaderThread
        if (cur != null && cur.isAlive) return
        val appCtx = context.applicationContext
        val t = Thread({
            val tmpLayers = IntArray(BATCH_MAX)
            val needBuf = ArrayList<Long>(512)
            val needDecodeBuf = ArrayList<MediaRow>(64)
            while (attachGen.get() == myAttachGen && !Thread.currentThread().isInterrupted) {
                try {
                    wakeSem.acquire()
                    wakeSem.drainPermits()
                } catch (_: InterruptedException) {
                    break
                }
                if (attachGen.get() != myAttachGen) break
                if (glState != GlState.READY) continue
                val w = windowRef.get() ?: continue
                val snapshot = entries
                if (snapshot.isEmpty() || w.gen != dataGen.get()) continue
                val epoch = glEpoch.get()

                val padBefore = when {
                    w.dir < 0 -> (span * 12).coerceAtLeast(64)
                    w.dir > 0 -> (span * 2).coerceAtLeast(16)
                    else -> (span * 4).coerceAtLeast(32)
                }
                val padAfter = when {
                    w.dir > 0 -> (span * 12).coerceAtLeast(64)
                    w.dir < 0 -> (span * 2).coerceAtLeast(16)
                    else -> (span * 4).coerceAtLeast(32)
                }
                val from = (w.firstIdx - padBefore).coerceAtLeast(0)
                val to = (w.lastIdx + padAfter).coerceAtMost(snapshot.size - 1)
                val visStart = w.firstIdx.coerceIn(0, snapshot.size - 1)
                val visEnd = w.lastIdx.coerceIn(visStart, snapshot.size - 1)

                needBuf.clear()
                val visibleCount = visEnd - visStart + 1
                if (!w.highSpeed || visibleCount > SYNC_BATCH_MAX) {
                    for (i in visStart..visEnd) {
                        if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0Layers.contains(h) && !tier0Layers.isPending(h) &&
                            !tier1Layers.contains(h) && !tier1Layers.isPending(h)
                        ) {
                            needBuf.add(h)
                        }
                    }
                }
                if (w.dir >= 0) {
                    for (i in (visEnd + 1)..to) {
                        if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0Layers.contains(h) && !tier0Layers.isPending(h) &&
                            !tier1Layers.contains(h) && !tier1Layers.isPending(h)
                        ) {
                            needBuf.add(h)
                        }
                    }
                    for (i in (visStart - 1) downTo from) {
                        if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0Layers.contains(h) && !tier0Layers.isPending(h) &&
                            !tier1Layers.contains(h) && !tier1Layers.isPending(h)
                        ) {
                            needBuf.add(h)
                        }
                    }
                } else {
                    for (i in (visStart - 1) downTo from) {
                        if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0Layers.contains(h) && !tier0Layers.isPending(h) &&
                            !tier1Layers.contains(h) && !tier1Layers.isPending(h)
                        ) {
                            needBuf.add(h)
                        }
                    }
                    for (i in (visEnd + 1)..to) {
                        if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0Layers.contains(h) && !tier0Layers.isPending(h) &&
                            !tier1Layers.contains(h) && !tier1Layers.isPending(h)
                        ) {
                            needBuf.add(h)
                        }
                    }
                }
                // H-R02: 永続化失敗時の RAM フォールバックタイルを freeJobs が空いたタイミングで再供給する
                if (ramFallbackBitmaps.isNotEmpty() && glState == GlState.READY && attachGen.get() == myAttachGen) {
                    val it = ramFallbackBitmaps.entries.iterator()
                    while (it.hasNext() && glState == GlState.READY && glEpoch.get() == epoch) {
                        val (fh, fBmp) = it.next()
                        if (tier0Layers.contains(fh) || tier0Layers.isPending(fh)) continue
                        if (!enqueueRamFallbackUpload(fh, fBmp, epoch, w.seq)) break
                    }
                }
                if (needBuf.isNotEmpty() && w.gen == dataGen.get() && glState == GlState.READY && attachGen.get() == myAttachGen) {
                    enqueueMmapBatches(ULTRA_DIM, tier0Layers, needBuf, tmpLayers, epoch, w.seq)
                }

                if (w.highSpeed && w.gen == dataGen.get() && glState == GlState.READY && attachGen.get() == myAttachGen) {
                    // P1-C: 高速スクロール中の未生成区間でも、可視先頭の1件だけ低コスト生成を許可（全件ウォームアップは再開しない）
                    if (fastBakeInFlight.compareAndSet(false, true)) {
                        var targetRow: MediaRow? = null
                        for (i in visStart..visEnd) {
                            val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                            val h = ThumbEngine.thumbHash(mode, item.row)
                            if (!tier0Layers.contains(h) && !tier1Layers.contains(h) && !failedHashes.contains(h) &&
                                !ramFallbackBitmaps.containsKey(h) && (FmCore.thumbCacheFlags(h) and 1) == 0
                            ) {
                                targetRow = item.row
                                break
                            }
                        }
                        if (targetRow != null) {
                            val row = targetRow
                            val h = ThumbEngine.thumbHash(mode, row)
                            val genAtReq = w.gen
                            ThumbEngine.decodeAndCacheForAtlas(appCtx, mode, row, allowDuringFastScroll = true) { saveFlags, fallbackBmp, discarded ->
                                fastBakeInFlight.set(false)
                                if (attachGen.get() != myAttachGen || dataGen.get() != genAtReq) return@decodeAndCacheForAtlas
                                if (fallbackBmp != null) {
                                    // H-R02: freeJobs 枯渇時も再供給できるよう先に保持（上限128）
                                    if (ramFallbackBitmaps.size >= 128) {
                                        val oldest = ramFallbackBitmaps.keys.firstOrNull()
                                        if (oldest != null) ramFallbackBitmaps.remove(oldest)
                                    }
                                    ramFallbackBitmaps[h] = fallbackBmp
                                    if (!enqueueRamFallbackUpload(h, fallbackBmp, epoch, w.seq)) {
                                        signalLoader()
                                    }
                                } else {
                                    if (!discarded && (saveFlags and ThumbEngine.SAVE_ULTRA_OK) == 0) {
                                        failedHashes.add(h)
                                    }
                                    if ((saveFlags and ThumbEngine.SAVE_ULTRA_OK) != 0) {
                                        syncSkipInvalidateQueue.offer(h)
                                        requestRenderOnce()
                                        signalLoader()
                                    }
                                }
                            }
                        } else {
                            fastBakeInFlight.set(false)
                        }
                    }
                } else if (!w.highSpeed && w.gen == dataGen.get() && glState == GlState.READY && attachGen.get() == myAttachGen) {
                    val visFrom = w.firstIdx.coerceAtLeast(0)
                    val visTo = (w.lastIdx + span * 2).coerceAtMost(snapshot.size - 1)
                    needBuf.clear()
                    needDecodeBuf.clear()
                    for (i in visFrom..visTo) {
                        if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier1Layers.contains(h) && !tier1Layers.isPending(h)) {
                            needBuf.add(h)
                        }
                    }
                    if (needBuf.isNotEmpty() && w.gen == dataGen.get() && glState == GlState.READY && attachGen.get() == myAttachGen) {
                        enqueueMmapBatches(MICRO_DIM, tier1Layers, needBuf, tmpLayers, epoch, w.seq)
                    }
                    val budget = (128 - inFlightDecodes.size).coerceAtLeast(0)
                    if (budget > 0) {
                        for (i in visFrom..w.lastIdx.coerceAtMost(snapshot.size - 1)) {
                            if (w.gen != dataGen.get() || glState != GlState.READY || attachGen.get() != myAttachGen) break
                            val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                            val h = ThumbEngine.thumbHash(mode, item.row)
                            if (!tier1Layers.contains(h) && !tier1Layers.isPending(h) &&
                                !failedHashes.contains(h) && !inFlightDecodes.containsKey(h) &&
                                !ramFallbackBitmaps.containsKey(h)
                            ) {
                                needDecodeBuf.add(item.row)
                                if (needDecodeBuf.size >= budget) break
                            }
                        }
                    }
                    // Submit in reverse order because ThumbEngine.workers uses a LIFO queue:
                    // the top-most visible items end up at the head of the queue.
                    for (idx in needDecodeBuf.lastIndex downTo 0) {
                        val row = needDecodeBuf[idx]
                        val h = ThumbEngine.thumbHash(mode, row)
                        val token = Any()
                        if (inFlightDecodes.putIfAbsent(h, token) != null) continue
                        val genAtReq = w.gen
                        ThumbEngine.decodeAndCacheForAtlas(appCtx, mode, row) { saveFlags, fallbackBmp, discarded ->
                            if (!inFlightDecodes.remove(h, token)) return@decodeAndCacheForAtlas
                            if (attachGen.get() != myAttachGen || dataGen.get() != genAtReq) {
                                return@decodeAndCacheForAtlas
                            }
                            if (fallbackBmp != null) {
                                if (ramFallbackBitmaps.size >= 128) {
                                    val oldest = ramFallbackBitmaps.keys.firstOrNull()
                                    if (oldest != null) ramFallbackBitmaps.remove(oldest)
                                }
                                ramFallbackBitmaps[h] = fallbackBmp
                                enqueueRamFallbackUpload(h, fallbackBmp, epoch, w.seq)
                            } else {
                                if (!discarded && (saveFlags and ThumbEngine.SAVE_MICRO_OK) == 0 && !highSpeed) {
                                    // H-04: Micro 永続化失敗時は失敗集合へ登録し、無限再デコードを防止
                                    failedHashes.add(h)
                                }
                                if (saveFlags != 0) {
                                    syncSkipInvalidateQueue.offer(h)
                                    requestRenderOnce()
                                }
                            }
                            val nDone = decodedSinceWake.incrementAndGet()
                            if (nDone >= 16 || inFlightDecodes.isEmpty()) {
                                if (decodedSinceWake.getAndSet(0) > 0) {
                                    signalLoader()
                                }
                            } else if (wakeScheduled.compareAndSet(false, true)) {
                                if (!postDelayed(wakeRunnable, 12L)) {
                                    wakeScheduled.set(false)
                                    if (decodedSinceWake.getAndSet(0) > 0) {
                                        signalLoader()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }, "GlGridLoader").apply {
            isDaemon = true
            start()
        }
        loaderThread = t
    }

    private fun enqueueRamFallbackUpload(hash: Long, src: Bitmap, epoch: Int, seq: Int): Boolean {
        if (src.isRecycled || src.width <= 0 || src.height <= 0 || glState != GlState.READY || glEpoch.get() != epoch) {
            return false
        }
        val job = freeJobs.poll() ?: run {
            jobsExhausted.set(true)
            return false
        }
        var reserved = 0
        var enqueued = false
        try {
            val side = minOf(src.width, src.height)
            val sx = (src.width - side) / 2
            val sy = (src.height - side) / 2
            val bmp = Bitmap.createBitmap(ULTRA_DIM, ULTRA_DIM, Bitmap.Config.RGB_565)
            try {
                val c = Canvas(bmp)
                c.drawColor(Color.BLACK)
                c.drawBitmap(src, Rect(sx, sy, sx + side, sy + side), Rect(0, 0, ULTRA_DIM, ULTRA_DIM), null)
                job.hashes[0] = hash
                job.hitMask[0] = 1
                job.buf.clear()
                bmp.copyPixelsToBuffer(job.buf)
            } finally {
                bmp.recycle()
            }
            val tmp = IntArray(1)
            reserved = tier0Layers.reserveAndMarkPending(epoch, job.hashes, job.hitMask, 1, job.layers, tmp)
            if (reserved <= 0) {
                freeJobs.offer(job)
                return false
            }
            job.tileDim = ULTRA_DIM
            job.count = 1
            job.nextIndex = 0
            job.epoch = epoch
            job.seq = seq
            enqueued = uploadQueue.offer(job)
            if (!enqueued) {
                tier0Layers.releaseLayers(epoch, job.hashes, job.layers, 0, 1)
                freeJobs.offer(job)
                return false
            }
        } catch (_: Throwable) {
            // M-R03: 未投入時のみ予約レイヤー解放＆ジョブ返却を行い、二重管理を防止
            if (!enqueued) {
                if (reserved > 0) {
                    tier0Layers.releaseLayers(epoch, job.hashes, job.layers, 0, 1)
                }
                freeJobs.offer(job)
                return false
            }
        }
        requestRenderOnce()
        return true
    }

    private fun enqueueMmapBatches(
        tileDim: Int,
        pool: LayerPool,
        hashes: List<Long>,
        tmpLayers: IntArray,
        epoch: Int,
        seq: Int
    ) {
        var idx = 0
        val n = hashes.size
        while (idx < n && glState == GlState.READY && glEpoch.get() == epoch) {
            if (highSpeed && seq < windowSeq.get() - 1) break
            var job = freeJobs.poll()
            if (job == null) {
                // M-03: フラグ設定後に再 poll して通知の取りこぼし（lost wakeup）を防ぐ
                jobsExhausted.set(true)
                job = freeJobs.poll()
                if (job == null) {
                    break
                }
                jobsExhausted.set(false)
            }
            val count = (n - idx).coerceAtMost(BATCH_MAX)
            for (i in 0 until count) job.hashes[i] = hashes[idx + i]
            job.buf.clear()

            val hits = FmCore.fillDirectBufferFromMmapCount(job.hashes, count, tileDim, job.buf, job.hitMask)
            if (glEpoch.get() != epoch) {
                freeJobs.offer(job)
                break
            }
            if (hits <= 0) {
                freeJobs.offer(job)
                idx += count
                continue
            }
            val reserved = pool.reserveAndMarkPending(epoch, job.hashes, job.hitMask, count, job.layers, tmpLayers)
            if (reserved <= 0) {
                freeJobs.offer(job)
                break
            }
            job.tileDim = tileDim
            job.count = count
            job.nextIndex = 0
            job.epoch = epoch
            job.seq = seq
            uploadQueue.offer(job)
            requestRenderOnce()
            idx += count
        }
    }

    private val renderer = object : Renderer {
        private var program = 0
        private var uViewportLoc = 0
        private var uScrollYLoc = 0
        private var uTexUltraLoc = 0
        private var uTexMicroLoc = 0
        private var quadVbo = 0
        private var instVbo = 0
        private var vao = 0
        private var texUltra = 0
        private var texMicro = 0
        private var viewW = 1
        private var viewH = 1
        private var perfLastLogNs = 0L
        private var pendingJob: UploadJob? = null
        private val syncHashes = LongArray(SYNC_BATCH_MAX)
        private val syncChunkHashes = LongArray(SYNC_CHUNK)
        private val syncHitMask = ByteArray(SYNC_CHUNK)
        private val syncLayers = IntArray(SYNC_CHUNK)
        private val syncTmpLayers = IntArray(SYNC_CHUNK)
        // M-02: 直近で mmap ミスと判明したハッシュを一時スキップし、後続の生成済みタイルを飢餓にしない
        private val syncMissSkip = HashMap<Long, Long>(256)
        private var lastSyncDataGen = -1
        private val syncBuf: ByteBuffer = ByteBuffer
            .allocateDirect(SYNC_BATCH_MAX * ULTRA_DIM * ULTRA_DIM * 2)
            .order(ByteOrder.nativeOrder())
        private val runBuf: ByteBuffer = ByteBuffer
            .allocateDirect(
                maxOf(
                    SYNC_BATCH_MAX * ULTRA_DIM * ULTRA_DIM * 2,
                    BATCH_MAX * MICRO_DIM * MICRO_DIM * 2
                )
            )
            .order(ByteOrder.nativeOrder())
        private val bgColor: Int = run {
            val tv = android.util.TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.colorBackground, tv, true) &&
                tv.type in android.util.TypedValue.TYPE_FIRST_COLOR_INT..android.util.TypedValue.TYPE_LAST_COLOR_INT
            ) {
                tv.data
            } else {
                0xFF121212.toInt()
            }
        }
        private val instanceFloats = FloatArray(MAX_INSTANCES * FLOATS_PER_INSTANCE)
        private val instanceBuf: FloatBuffer = ByteBuffer
            .allocateDirect(MAX_INSTANCES * FLOATS_PER_INSTANCE * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        private fun failInit(msg: String) {
            Log.w(TAG, msg)
            if (texUltra != 0 || texMicro != 0) {
                GLES30.glDeleteTextures(2, intArrayOf(texUltra, texMicro), 0)
                texUltra = 0
                texMicro = 0
            }
            if (quadVbo != 0 || instVbo != 0) {
                GLES30.glDeleteBuffers(2, intArrayOf(quadVbo, instVbo), 0)
                quadVbo = 0
                instVbo = 0
            }
            if (vao != 0) {
                GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
                vao = 0
            }
            if (program != 0) {
                GLES30.glDeleteProgram(program)
                program = 0
            }
            glState = GlState.FAILED
            post { onGlInitFailed?.invoke() }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            glState = GlState.INIT
            pendingJob?.let { j ->
                j.buf.clear()
                freeJobs.offer(j)
                pendingJob = null
            }
            while (true) {
                val job = uploadQueue.poll() ?: break
                job.buf.clear()
                freeJobs.offer(job)
            }

            GLES30.glClearColor(
                Color.red(bgColor) / 255f,
                Color.green(bgColor) / 255f,
                Color.blue(bgColor) / 255f,
                1f
            )
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)

            val vsSrc = """
                #version 300 es
                layout(location = 0) in vec2 aQuad;
                layout(location = 1) in vec4 aRect;
                layout(location = 2) in float aLayer;
                layout(location = 3) in float aMode;
                uniform vec2 uViewport;
                uniform float uScrollY;
                out vec2 vUv;
                flat out highp float vLayer;
                flat out highp float vMode;
                void main() {
                    vec2 px = vec2(aRect.x + aQuad.x * aRect.z, (aRect.y - uScrollY) + aQuad.y * aRect.w);
                    vec2 ndc = vec2((px.x / uViewport.x) * 2.0 - 1.0, 1.0 - (px.y / uViewport.y) * 2.0);
                    gl_Position = vec4(ndc, 0.0, 1.0);
                    vUv = aQuad;
                    vLayer = aLayer;
                    vMode = aMode;
                }
            """.trimIndent()

            val fsSrc = """
                #version 300 es
                precision highp float;
                precision highp sampler2DArray;
                uniform sampler2DArray uTexUltra;
                uniform sampler2DArray uTexMicro;
                in vec2 vUv;
                flat in highp float vLayer;
                flat in highp float vMode;
                out vec4 fragColor;
                void main() {
                    int m = int(vMode + 0.5);
                    int tier = m & 3;
                    bool sel = (m & 4) != 0;
                    vec4 col;
                    if (tier == 2) {
                        col = texture(uTexMicro, vec3(vUv, vLayer));
                    } else if (tier == 1) {
                        col = texture(uTexUltra, vec3(vUv, vLayer));
                    } else {
                        col = vec4(0.149, 0.196, 0.220, 1.0);
                    }
                    if (sel) {
                        col = mix(col, vec4(0.129, 0.588, 0.953, 1.0), 0.38);
                    }
                    fragColor = col;
                }
            """.trimIndent()

            val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
            if (vs == 0 || fs == 0) {
                if (vs != 0) GLES30.glDeleteShader(vs)
                if (fs != 0) GLES30.glDeleteShader(fs)
                failInit("Shader compile failed")
                return
            }
            program = GLES30.glCreateProgram()
            GLES30.glAttachShader(program, vs)
            GLES30.glAttachShader(program, fs)
            GLES30.glLinkProgram(program)
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)

            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
            if (program == 0 || linkStatus[0] == 0) {
                val log = if (program != 0) GLES30.glGetProgramInfoLog(program) else ""
                failInit("Program link failed: $log")
                return
            }

            uViewportLoc = GLES30.glGetUniformLocation(program, "uViewport")
            uScrollYLoc = GLES30.glGetUniformLocation(program, "uScrollY")
            uTexUltraLoc = GLES30.glGetUniformLocation(program, "uTexUltra")
            uTexMicroLoc = GLES30.glGetUniformLocation(program, "uTexMicro")

            val vaos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            vao = vaos[0]
            GLES30.glBindVertexArray(vao)

            val vbos = IntArray(2)
            GLES30.glGenBuffers(2, vbos, 0)
            quadVbo = vbos[0]
            instVbo = vbos[1]

            val quadData = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
            val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quadBuf.put(quadData).position(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.size * 4, quadBuf, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)

            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, MAX_INSTANCES * FLOATS_PER_INSTANCE * 4, null, GLES30.GL_STREAM_DRAW)
            val stride = FLOATS_PER_INSTANCE * 4
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, stride, 0)
            GLES30.glVertexAttribDivisor(1, 1)

            GLES30.glEnableVertexAttribArray(2)
            GLES30.glVertexAttribPointer(2, 1, GLES30.GL_FLOAT, false, stride, 16)
            GLES30.glVertexAttribDivisor(2, 1)

            GLES30.glEnableVertexAttribArray(3)
            GLES30.glVertexAttribPointer(3, 1, GLES30.GL_FLOAT, false, stride, 20)
            GLES30.glVertexAttribDivisor(3, 1)
            GLES30.glBindVertexArray(0)

            val maxArr = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_ARRAY_TEXTURE_LAYERS, maxArr, 0)
            val gpuMaxLayers = if (maxArr[0] > 0) maxArr[0] else 256
            val uLayers = ULTRA_LAYERS.coerceAtMost(gpuMaxLayers)
            val mLayers = MICRO_LAYERS.coerceAtMost(gpuMaxLayers)
            val newEpoch = glEpoch.incrementAndGet()
            tier0Layers.setCapacity(uLayers, newEpoch)
            tier1Layers.setCapacity(mLayers, newEpoch)

            val texs = IntArray(2)
            GLES30.glGenTextures(2, texs, 0)
            texUltra = texs[0]
            texMicro = texs[1]

            initTexArray(texUltra, ULTRA_DIM, uLayers)
            initTexArray(texMicro, MICRO_DIM, mLayers)
            val err = GLES30.glGetError()
            if (err != GLES30.GL_NO_ERROR) {
                failInit("Texture init GL error: $err")
                return
            }

            glState = GlState.READY
            post { updateVisibleWindow() }
        }

        private fun initTexArray(texId: Int, dim: Int, layers: Int) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texId)
            GLES30.glTexStorage3D(GLES30.GL_TEXTURE_2D_ARRAY, 1, GLES30.GL_RGB565, dim, dim, layers)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        private fun compileShader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            if (s == 0) return 0
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val status = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "Shader compile error: ${GLES30.glGetShaderInfoLog(s)}")
                GLES30.glDeleteShader(s)
                return 0
            }
            return s
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width.coerceAtLeast(1)
            viewH = height.coerceAtLeast(1)
            GLES30.glViewport(0, 0, viewW, viewH)
        }

        private var lastUploadCount = 0

        private fun uploadBatchedRuns(
            tileDim: Int,
            srcBuf: ByteBuffer,
            hashes: LongArray,
            layers: IntArray,
            hitMask: ByteArray,
            startIndex: Int,
            count: Int,
            pool: LayerPool,
            maxUploads: Int,
            deadlineNs: Long,
            enforceDeadline: Boolean,
            checkAlreadyInPool: Boolean,
            initialUploaded: Int
        ): Int {
            val itemBytes = tileDim * tileDim * 2
            var uploaded = initialUploaded
            var i = startIndex
            while (i < count) {
                if (hitMask[i].toInt() == 0 || layers[i] < 0) {
                    i++
                    continue
                }
                if (checkAlreadyInPool && pool.contains(hashes[i])) {
                    hitMask[i] = 0
                    i++
                    continue
                }
                if (enforceDeadline &&
                    (uploaded >= maxUploads || (uploaded > 0 && System.nanoTime() >= deadlineNs))
                ) {
                    lastUploadCount = uploaded
                    return i
                }
                val runStartIdx = i
                val runStartLayer = layers[i]
                var runLen = 1
                var srcContiguous = true
                var j = i + 1
                while (j < count) {
                    if (hitMask[j].toInt() == 0 || layers[j] < 0) {
                        j++
                        continue
                    }
                    if (checkAlreadyInPool && pool.contains(hashes[j])) {
                        hitMask[j] = 0
                        j++
                        continue
                    }
                    if (layers[j] != runStartLayer + runLen) break
                    if (enforceDeadline && uploaded + runLen >= maxUploads) break
                    if (j != runStartIdx + runLen) srcContiguous = false
                    runLen++
                    j++
                }
                val uploadBuf: ByteBuffer
                if (srcContiguous) {
                    srcBuf.limit((runStartIdx + runLen) * itemBytes)
                    srcBuf.position(runStartIdx * itemBytes)
                    uploadBuf = srcBuf
                } else {
                    runBuf.clear()
                    var packed = 0
                    var k = runStartIdx
                    while (k < j && packed < runLen) {
                        if (hitMask[k].toInt() != 0 && layers[k] == runStartLayer + packed) {
                            srcBuf.limit((k + 1) * itemBytes)
                            srcBuf.position(k * itemBytes)
                            runBuf.put(srcBuf)
                            packed++
                        }
                        k++
                    }
                    runBuf.flip()
                    uploadBuf = runBuf
                }
                GLES30.glTexSubImage3D(
                    GLES30.GL_TEXTURE_2D_ARRAY,
                    0,
                    0,
                    0,
                    runStartLayer,
                    tileDim,
                    tileDim,
                    runLen,
                    GLES30.GL_RGB,
                    GLES30.GL_UNSIGNED_SHORT_5_6_5,
                    uploadBuf
                )
                uploaded += runLen
                i = j
            }
            lastUploadCount = uploaded
            return -1
        }

        override fun onDrawFrame(gl: GL10?) {
            renderRequested.set(false)
            if (program == 0 || glState != GlState.READY) {
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            val perfOn = Log.isLoggable("FM_PERF", Log.DEBUG)
            val tStartNs = System.nanoTime()
            val frameUploadDeadlineNs = tStartNs + frameBudgetNs
            val curEpoch = glEpoch.get()
            var uploadedTiles = 0
            var syncUploaded = 0
            var unbakedCount = 0
            var needMoreRender = false

            val list = entries
            val sp = span
            val sy = scrollYPos
            val cs = if (list.isNotEmpty() && sp > 0 && viewW > 0) (viewW - padH * 2f) / sp else 0f
            val totalRows = if (cs > 0f) (list.size + sp - 1) / sp else 0
            val firstRow = if (totalRows > 0) (sy / cs).toInt().coerceIn(0, totalRows - 1) else 0
            val lastRow = if (totalRows > 0) ((sy + viewH) / cs).toInt().coerceIn(firstRow, totalRows - 1) else -1

            // 1. Synchronous fast-path: chunked mmap read + batched upload under unified frame budget
            val curDataGen = dataGen.get()
            if (curDataGen != lastSyncDataGen) {
                syncMissSkip.clear()
                syncSkipInvalidateQueue.clear()
                lastSyncDataGen = curDataGen
            } else {
                // M-R02: 生成成功したハッシュだけ個別にスキップ解除する
                while (true) {
                    val hDone = syncSkipInvalidateQueue.poll() ?: break
                    syncMissSkip.remove(hDone)
                }
                if (syncMissSkip.size > 1024) {
                    syncMissSkip.clear()
                }
            }
            if (cs > 0f && lastRow >= firstRow) {
                var needSync = 0
                var hasOverflow = false
                for (r in firstRow..lastRow) {
                    for (c in 0 until sp) {
                        val idx = r * sp + c
                        if (idx >= list.size) break
                        val item = list[idx] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (tier1Layers.lookup(h) < 0 && tier0Layers.lookup(h) < 0 && !tier0Layers.isPending(h)) {
                            val skipUntil = syncMissSkip[h]
                            if (skipUntil != null) {
                                if (tStartNs < skipUntil) continue
                                syncMissSkip.remove(h)
                            }
                            if (needSync < SYNC_BATCH_MAX) {
                                syncHashes[needSync++] = h
                            } else {
                                hasOverflow = true
                                break
                            }
                        }
                    }
                    if (hasOverflow) break
                }
                if (needSync > 0) {
                    var offset = 0
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texUltra)
                    while (offset < needSync) {
                        // P1-E / M-01: 先頭チャンク(16件)のみ最低進捗保証し、以降は mmap 取得前・転送中ともに予算判定
                        if (offset > 0 && System.nanoTime() >= frameUploadDeadlineNs) {
                            needMoreRender = true
                            break
                        }
                        val chunkLen = (needSync - offset).coerceAtMost(SYNC_CHUNK)
                        System.arraycopy(syncHashes, offset, syncChunkHashes, 0, chunkLen)
                        syncBuf.clear()
                        val hits = FmCore.fillDirectBufferFromMmapCount(syncChunkHashes, chunkLen, ULTRA_DIM, syncBuf, syncHitMask)
                        unbakedCount += (chunkLen - hits).coerceAtLeast(0)
                        val missExpireNs = tStartNs + 300_000_000L
                        for (i in 0 until chunkLen) {
                            if (syncHitMask[i].toInt() == 0) {
                                syncMissSkip[syncChunkHashes[i]] = missExpireNs
                            }
                        }
                        if (hits > 0) {
                            val reserved = tier0Layers.reserveAndMarkPending(curEpoch, syncChunkHashes, syncHitMask, chunkLen, syncLayers, syncTmpLayers)
                            if (reserved > 0) {
                                val pausedAt = uploadBatchedRuns(
                                    tileDim = ULTRA_DIM,
                                    srcBuf = syncBuf,
                                    hashes = syncChunkHashes,
                                    layers = syncLayers,
                                    hitMask = syncHitMask,
                                    startIndex = 0,
                                    count = chunkLen,
                                    pool = tier0Layers,
                                    maxUploads = SYNC_BATCH_MAX,
                                    deadlineNs = frameUploadDeadlineNs,
                                    enforceDeadline = offset > 0,
                                    checkAlreadyInPool = false,
                                    initialUploaded = uploadedTiles
                                )
                                syncUploaded = lastUploadCount
                                uploadedTiles = lastUploadCount
                                val commitEnd = if (pausedAt >= 0) pausedAt else chunkLen
                                tier0Layers.commitHits(curEpoch, syncChunkHashes, syncLayers, syncHitMask, 0, commitEnd)
                                if (pausedAt >= 0) {
                                    tier0Layers.releaseLayers(curEpoch, syncChunkHashes, syncLayers, pausedAt, chunkLen)
                                    needMoreRender = true
                                    break
                                }
                            }
                            syncBuf.clear()
                        }
                        offset += chunkLen
                    }
                }
                if (hasOverflow && syncUploaded > 0) needMoreRender = true
            }
            val tAfterSyncNs = if (perfOn) System.nanoTime() else 0L

            // 2. Drain background uploadQueue (drop stale jobs during fast scroll, honor frame budget)
            val bgDeadlineNs = frameUploadDeadlineNs
            val curSeq = windowSeq.get()
            val isFast = highSpeed
            while (true) {
                val curPending = pendingJob
                val peeked = curPending ?: uploadQueue.peek() ?: break
                val isStale = peeked.epoch != curEpoch || (isFast && peeked.seq < curSeq - 1)
                if (!isStale && (uploadedTiles >= MAX_UPLOADS_PER_FRAME ||
                        System.nanoTime() >= bgDeadlineNs)
                ) {
                    needMoreRender = true
                    break
                }
                val job = if (curPending != null) {
                    pendingJob = null
                    curPending
                } else {
                    uploadQueue.poll() ?: break
                }
                val isUltra = job.tileDim == ULTRA_DIM
                val pool = if (isUltra) tier0Layers else tier1Layers
                if (job.epoch == curEpoch && !(isFast && job.seq < curSeq - 1)) {
                    val texId = if (isUltra) texUltra else texMicro
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texId)
                    val pausedAt = uploadBatchedRuns(
                        tileDim = job.tileDim,
                        srcBuf = job.buf,
                        hashes = job.hashes,
                        layers = job.layers,
                        hitMask = job.hitMask,
                        startIndex = job.nextIndex,
                        count = job.count,
                        pool = pool,
                        maxUploads = MAX_UPLOADS_PER_FRAME,
                        deadlineNs = bgDeadlineNs,
                        enforceDeadline = true,
                        checkAlreadyInPool = true,
                        initialUploaded = uploadedTiles
                    )
                    uploadedTiles = lastUploadCount
                    if (pausedAt >= 0) {
                        pool.commitHits(curEpoch, job.hashes, job.layers, job.hitMask, job.nextIndex, pausedAt)
                        job.nextIndex = pausedAt
                        pendingJob = job
                        needMoreRender = true
                        break
                    } else {
                        pool.commitHits(curEpoch, job.hashes, job.layers, job.hitMask, job.nextIndex, job.count)
                    }
                } else {
                    pool.releaseLayers(job.epoch, job.hashes, job.layers, job.nextIndex, job.count)
                }
                job.buf.clear()
                job.nextIndex = 0
                freeJobs.offer(job)
                if (jobsExhausted.compareAndSet(true, false)) {
                    signalLoader()
                }
            }
            if (needMoreRender || pendingJob != null || uploadQueue.isNotEmpty()) {
                requestRender()
            }
            val tAfterUploadNs = if (perfOn) System.nanoTime() else 0L

            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            if (cs <= 0f || lastRow < firstRow) return

            var instCount = 0
            var hitTier1 = 0
            var hitTier0 = 0
            var missCount = 0
            val w = cs - cellGap * 2f
            val selKeys = selectedKeys
            val hasSelection = selKeys.isNotEmpty()
            for (r in firstRow..lastRow) {
                val y = r * cs + cellGap
                for (c in 0 until sp) {
                    val idx = r * sp + c
                    if (idx >= list.size || instCount >= MAX_INSTANCES) break
                    val item = list[idx] as? GridEntry.MediaItem ?: continue
                    val row = item.row
                    val h = ThumbEngine.thumbHash(mode, row)
                    val l1 = tier1Layers.lookup(h)
                    var tierMode = 0
                    var layer = 0f
                    if (l1 >= 0) {
                        tierMode = 2
                        layer = l1.toFloat()
                        hitTier1++
                    } else {
                        val l0 = tier0Layers.lookup(h)
                        if (l0 >= 0) {
                            tierMode = 1
                            layer = l0.toFloat()
                            hitTier0++
                        } else {
                            missCount++
                        }
                    }
                    if (hasSelection && selKeys.contains(row.selectionKey)) tierMode = tierMode or 4

                    val base = instCount * FLOATS_PER_INSTANCE
                    instanceFloats[base] = padH + c * cs + cellGap
                    instanceFloats[base + 1] = y
                    instanceFloats[base + 2] = w
                    instanceFloats[base + 3] = w
                    instanceFloats[base + 4] = layer
                    instanceFloats[base + 5] = tierMode.toFloat()
                    instCount++
                }
                if (instCount >= MAX_INSTANCES) break
            }

            if (instCount == 0) return

            GLES30.glUseProgram(program)
            GLES30.glUniform2f(uViewportLoc, viewW.toFloat(), viewH.toFloat())
            GLES30.glUniform1f(uScrollYLoc, sy)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texUltra)
            GLES30.glUniform1i(uTexUltraLoc, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texMicro)
            GLES30.glUniform1i(uTexMicroLoc, 1)

            instanceBuf.clear()
            instanceBuf.put(instanceFloats, 0, instCount * FLOATS_PER_INSTANCE)
            instanceBuf.flip()

            GLES30.glBindVertexArray(vao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
            GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, instCount * FLOATS_PER_INSTANCE * 4, instanceBuf)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, instCount)
            GLES30.glBindVertexArray(0)

            if (perfOn) {
                val now = System.nanoTime()
                if (now - perfLastLogNs >= 80_000_000L || missCount > 0 || uploadedTiles > 0) {
                    perfLastLogNs = now
                    val syncUs = (tAfterSyncNs - tStartNs) / 1000L
                    val uploadUs = (tAfterUploadNs - tStartNs) / 1000L
                    val drawUs = (now - tAfterUploadNs) / 1000L
                    Log.d(
                        "FM_PERF",
                        "vis=$instCount t1=$hitTier1 t0=$hitTier0 miss=$missCount unbaked=$unbakedCount syncUp=$syncUploaded up=$uploadedTiles q=${uploadQueue.size} syncUs=$syncUs upUs=$uploadUs drawUs=$drawUs span=$sp"
                    )
                }
            }
        }
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            lastMoveTimeNs = System.nanoTime()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val now = System.nanoTime()
            val dtMs = ((now - lastMoveTimeNs) / 1_000_000L).coerceAtLeast(1L)
            val vel = abs(distanceY) * 1000f / dtMs
            lastMoveTimeNs = now

            val next = (scrollYPos + distanceY).coerceIn(0f, maxScrollY())
            if (next != scrollYPos) {
                scrollDir = if (next > scrollYPos) 1 else -1
                scrollYPos = next
                updateSpeedState(vel)
                updateVisibleWindow()
                onScrollChanged?.invoke()
                requestRender()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val maxY = maxScrollY().toInt()
            if (maxY <= 0) return false
            setHighSpeedMode(abs(velocityY) > height * 2.5f)
            scroller.fling(0, scrollYPos.toInt(), 0, (-velocityY).toInt(), 0, 0, 0, maxY)
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val row = hitTestRow(e.x, e.y) ?: return false
            onItemClick?.invoke(row)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val row = hitTestRow(e.x, e.y) ?: return
            onItemLongClick?.invoke(row)
        }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            isPinching = true
            pinchScale = 1f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinchScale *= detector.scaleFactor
            if (pinchScale < 0.82f) {
                onPinchSpanDelta?.invoke(1)
                pinchScale = 1f
            } else if (pinchScale > 1.22f) {
                onPinchSpanDelta?.invoke(-1)
                pinchScale = 1f
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isPinching = false
            pinchScale = 1f
        }
    })

    init {
        setEGLContextClientVersion(3)
        setEGLContextFactory(object : EGLContextFactory {
            private val EGL_CONTEXT_CLIENT_VERSION = 0x3098
            override fun createContext(egl: EGL10, display: EGLDisplay, eglConfig: EGLConfig): EGLContext? {
                val attribList = intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 3, EGL10.EGL_NONE)
                val ctx = try {
                    egl.eglCreateContext(display, eglConfig, EGL10.EGL_NO_CONTEXT, attribList)
                } catch (_: Throwable) {
                    EGL10.EGL_NO_CONTEXT
                }
                if (ctx == null || ctx === EGL10.EGL_NO_CONTEXT) {
                    glState = GlState.FAILED
                    post { onGlInitFailed?.invoke() }
                    return EGL10.EGL_NO_CONTEXT
                }
                return ctx
            }

            override fun destroyContext(egl: EGL10, display: EGLDisplay, context: EGLContext) {
                if (context !== EGL10.EGL_NO_CONTEXT) {
                    egl.eglDestroyContext(display, context)
                }
            }
        })
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        rendererAttached = true
    }

    fun setData(newEntries: List<GridEntry>, newMode: Int, newSpan: Int, newSelectedKeys: Set<String>) {
        entries = newEntries
        mode = newMode
        span = newSpan.coerceAtLeast(1)
        selectedKeys = newSelectedKeys
        dataGen.incrementAndGet()
        inFlightDecodes.clear()
        failedHashes.clear()
        ramFallbackBitmaps.clear()
        syncSkipInvalidateQueue.clear()
        scrollYPos = scrollYPos.coerceIn(0f, maxScrollY())
        updateVisibleWindow()
        requestRender()
    }

    fun setSelectedKeys(keys: Set<String>) {
        selectedKeys = keys
        requestRender()
    }

    fun setExternalFastScrolling(fast: Boolean) {
        isExternalFast = fast
        setHighSpeedMode(fast)
        if (!fast) {
            updateVisibleWindow()
            requestRender()
        }
    }

    fun firstVisibleItemIndex(): Int {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return 0
        val firstRow = (scrollYPos / rh).toInt().coerceAtLeast(0)
        return (firstRow * span).coerceIn(0, entries.size - 1)
    }

    fun scrollToItemIndex(pos: Int) {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return
        val row = (pos.coerceIn(0, entries.size - 1)) / span
        val next = (row * rh).coerceIn(0f, maxScrollY())
        scrollDir = if (next > scrollYPos) 1 else if (next < scrollYPos) -1 else 0
        scrollYPos = next
        updateVisibleWindow()
        requestRender()
    }

    private fun rowHeight(): Float = if (width <= 0 || span <= 0) 0f else (width - padH * 2f) / span

    private fun totalRows(): Int = if (entries.isEmpty() || span <= 0) 0 else (entries.size + span - 1) / span

    private fun maxScrollY(): Float {
        val rh = rowHeight()
        if (rh <= 0f || height <= 0) return 0f
        return (totalRows() * rh - height).coerceAtLeast(0f)
    }

    private fun hitTestRow(x: Float, y: Float): MediaRow? {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return null
        val col = kotlin.math.floor((x - padH) / rh).toInt()
        val row = kotlin.math.floor((y + scrollYPos) / rh).toInt()
        if (col !in 0 until span || row < 0) return null
        val idx = row * span + col
        return (entries.getOrNull(idx) as? GridEntry.MediaItem)?.row
    }

    private fun updateSpeedState(velPxPerSec: Float) {
        val h = height.coerceAtLeast(1)
        if (velPxPerSec > h * 2.5f) setHighSpeedMode(true)
        else if (velPxPerSec < h * 0.8f) setHighSpeedMode(false)
    }

    private fun setHighSpeedMode(fast: Boolean) {
        if (highSpeed == fast) return
        highSpeed = fast
        ThumbEngine.setFastScrolling(fast)
        ThumbEngine.setScrolling(fast)
        if (!fast) inFlightDecodes.clear()
    }

    private fun updateVisibleWindow() {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return
        val total = totalRows()
        val firstRow = (scrollYPos / rh).toInt().coerceIn(0, (total - 1).coerceAtLeast(0))
        val lastRow = ((scrollYPos + height) / rh).toInt().coerceIn(firstRow, (total - 1).coerceAtLeast(0))
        val firstIdx = (firstRow * span).coerceIn(0, entries.size - 1)
        val lastIdx = ((lastRow + 1) * span - 1).coerceIn(firstIdx, entries.size - 1)
        val seq = windowSeq.incrementAndGet()
        windowRef.set(VisibleWindow(firstIdx, lastIdx, dataGen.get(), highSpeed, scrollDir, seq))
        signalLoader()
    }

    private fun signalLoader() {
        if (wakeSem.availablePermits() == 0) wakeSem.release()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scrollYPos = scrollYPos.coerceIn(0f, maxScrollY())
        updateVisibleWindow()
        requestRender()
    }

    override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            setHighSpeedMode(false)
        } else {
            inFlightDecodes.clear()
            updateVisibleWindow()
            requestRender()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            isTouching = true
            isPinching = false
            wasMultiTouch = false
            pinchScale = 1f
        }
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount >= 2 || isPinching || wasMultiTouch) {
            if (!wasMultiTouch) {
                wasMultiTouch = true
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                gestureDetector.onTouchEvent(cancel)
                cancel.recycle()
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                isTouching = false
                isPinching = false
                wasMultiTouch = false
            }
            return true
        }
        val handled = gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            isTouching = false
            if (scroller.isFinished && highSpeed && !isExternalFast) {
                setHighSpeedMode(false)
                updateVisibleWindow()
                requestRender()
            }
        }
        return handled || super.onTouchEvent(event)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val next = scroller.currY.toFloat().coerceIn(0f, maxScrollY())
            scrollDir = if (next > scrollYPos) 1 else if (next < scrollYPos) -1 else scrollDir
            scrollYPos = next
            updateSpeedState(scroller.currVelocity)
            updateVisibleWindow()
            onScrollChanged?.invoke()
            requestRender()
            postInvalidateOnAnimation()
        } else if (highSpeed && !isPinching && !isTouching && !isExternalFast) {
            scrollDir = 0
            setHighSpeedMode(false)
            updateVisibleWindow()
            requestRender()
        }
    }

    private fun updateFrameBudget() {
        val hz = (display?.refreshRate ?: 60f).coerceIn(30f, 240f)
        // リフレッシュ周期の約 65% を同期＋背景アップロード合算予算に割り当て（120Hz≈5.4ms, 60Hzは上限10ms）
        frameBudgetNs = ((1_000_000_000.0 / hz) * 0.65).toLong().coerceIn(3_000_000L, 10_000_000L)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            updateFrameBudget()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateFrameBudget()
        attachGen.incrementAndGet()
        startLoaderIfNeeded()
        updateVisibleWindow()
    }

    override fun onDetachedFromWindow() {
        attachGen.incrementAndGet()
        removeCallbacks(wakeRunnable)
        wakeScheduled.set(false)
        decodedSinceWake.set(0)
        inFlightDecodes.clear()
        ramFallbackBitmaps.clear()
        syncSkipInvalidateQueue.clear()
        setHighSpeedMode(false)
        wakeSem.release()
        loaderThread?.interrupt()
        loaderThread = null
        super.onDetachedFromWindow()
    }

    // ---- FastScrollTarget ----

    override fun canFastScroll(): Boolean = maxScrollY() > 24f * density
    override fun fastScrollItemCount(): Int = entries.size
    override fun fastScrollSpanCount(): Int = span
    override fun fastScrollFraction(): Float {
        val m = maxScrollY()
        return if (m <= 0f) 0f else (scrollYPos / m).coerceIn(0f, 1f)
    }
    override fun fastScrollToPosition(pos: Int) {
        setHighSpeedMode(true)
        scrollToItemIndex(pos)
    }
    override fun stopFastScroll() {
        scroller.forceFinished(true)
    }
}
