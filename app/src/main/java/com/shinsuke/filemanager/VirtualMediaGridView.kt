package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil

class VirtualMediaGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), FastScrollTarget {

    private data class VisibleWindow(
        val firstIdx: Int,
        val lastIdx: Int,
        val gen: Int,
        val highSpeed: Boolean,
        val dir: Int
    )

    private class AtlasPool(
        val tileDim: Int,
        private val maxPages: Int
    ) {
        private val cols = 16
        private val slotsPerPage = cols * cols // 256
        private val pageDim = cols * tileDim
        private val totalSlots = maxPages * slotsPerPage

        private val pages = arrayOfNulls<Bitmap>(maxPages)
        private val pageLocks = Array(maxPages) { Any() }
        private val slotToHash = LongArray(totalSlots)
        private val hashToLoc = ConcurrentHashMap<Long, Int>(totalSlots)
        private var cursor = 0
        private val slotBuf = IntArray(slotsPerPage)
        private val batchHashes = LongArray(slotsPerPage)
        private val batchSlots = IntArray(slotsPerPage)
        private val hitMask = ByteArray(slotsPerPage)
        private val directBuf: java.nio.ByteBuffer = java.nio.ByteBuffer
            .allocateDirect(slotsPerPage * tileDim * tileDim * 2)
            .order(java.nio.ByteOrder.nativeOrder())
        // M-04: ページ全体の往復コピー（4〜16MiB）を避け、ヒットした矩形タイルのみ描画する
        private val tileScratchBmp: Bitmap = Bitmap.createBitmap(tileDim, tileDim, Bitmap.Config.RGB_565)
        private val tileScratchBytes = ByteArray(tileDim * tileDim * 2)
        private val tileScratchWrap: java.nio.ByteBuffer = java.nio.ByteBuffer.wrap(tileScratchBytes)
        private val pageCanvases = arrayOfNulls<Canvas>(maxPages)

        @Synchronized
        fun clear() {
            hashToLoc.clear()
            slotToHash.fill(0L)
            cursor = 0
            for (i in pages.indices) {
                synchronized(pageLocks[i]) {
                    pageCanvases[i] = null
                    pages[i]?.let { if (!it.isRecycled) it.recycle() }
                    pages[i] = null
                }
            }
        }

        fun contains(hash: Long): Boolean = hashToLoc.containsKey(hash)

        fun drawTile(hash: Long, canvas: Canvas, outSrc: Rect, dst: RectF, paint: Paint): Boolean {
            val loc = hashToLoc[hash] ?: return false
            val pageIdx = loc ushr 8
            val slotIdx = loc and 0xFF
            if (pageIdx !in pages.indices) return false
            synchronized(pageLocks[pageIdx]) {
                if (slotToHash[pageIdx * slotsPerPage + slotIdx] != hash) return false
                val bmp = pages[pageIdx] ?: return false
                if (bmp.isRecycled) return false
                val sx = (slotIdx % cols) * tileDim
                val sy = (slotIdx / cols) * tileDim
                outSrc.set(sx, sy, sx + tileDim, sy + tileDim)
                canvas.drawBitmap(bmp, outSrc, dst, paint)
                return true
            }
        }

        @Synchronized
        fun fillBatch(hashes: List<Long>): Int {
            if (hashes.isEmpty()) return 0
            var totalHits = 0
            var idx = 0
            val n = hashes.size
            while (idx < n) {
                val pageIdx = cursor / slotsPerPage
                val pageBase = pageIdx * slotsPerPage
                val want = n - idx
                var count = 0

                // Prefer free slots on current page so misses never waste slots
                for (s in 0 until slotsPerPage) {
                    if (slotToHash[pageBase + s] == 0L) {
                        slotBuf[count++] = s
                        if (count == want) break
                    }
                }
                if (count == 0) {
                    // Page is full: evict ring-buffer slots on this page
                    val startSlot = cursor % slotsPerPage
                    val spaceInPage = slotsPerPage - startSlot
                    count = want.coerceAtMost(spaceInPage)
                    for (i in 0 until count) {
                        slotBuf[i] = startSlot + i
                    }
                    cursor = (pageBase + startSlot + count) % totalSlots
                } else {
                    var freeLeft = 0
                    for (s in 0 until slotsPerPage) {
                        if (slotToHash[pageBase + s] == 0L) freeLeft++
                    }
                    if (freeLeft <= count) {
                        cursor = (pageBase + slotsPerPage) % totalSlots
                    }
                }

                for (i in 0 until count) {
                    batchHashes[i] = hashes[idx + i]
                    batchSlots[i] = slotBuf[i]
                }
                // P1-D-2: mmap 読み出しを pageLock の外で実施し、描画スレッドとのロック競合を回避
                directBuf.clear()
                val hCnt = FmCore.fillDirectBufferFromMmapCount(batchHashes, count, tileDim, directBuf, hitMask)
                val hits = if (hCnt > 0) {
                    val tileBytes = tileDim * tileDim * 2
                    synchronized(pageLocks[pageIdx]) {
                        var bmp = pages[pageIdx]
                        var pageCanvas = pageCanvases[pageIdx]
                        if (bmp == null || bmp.isRecycled || pageCanvas == null) {
                            bmp = Bitmap.createBitmap(pageDim, pageDim, Bitmap.Config.RGB_565)
                            pageCanvas = Canvas(bmp)
                            pages[pageIdx] = bmp
                            pageCanvases[pageIdx] = pageCanvas
                        }
                        for (i in 0 until count) {
                            if (hitMask[i].toInt() == 0) continue
                            val slotInPage = batchSlots[i]
                            val sx = (slotInPage % cols) * tileDim
                            val sy = (slotInPage / cols) * tileDim
                            directBuf.position(i * tileBytes)
                            directBuf.get(tileScratchBytes, 0, tileBytes)
                            tileScratchWrap.clear()
                            tileScratchBmp.copyPixelsFromBuffer(tileScratchWrap)
                            pageCanvas.drawBitmap(tileScratchBmp, sx.toFloat(), sy.toFloat(), null)
                            val absSlot = pageBase + slotInPage
                            val oldHash = slotToHash[absSlot]
                            if (oldHash != 0L) {
                                hashToLoc.remove(oldHash, (pageIdx shl 8) or slotInPage)
                            }
                            val h = batchHashes[i]
                            slotToHash[absSlot] = h
                            hashToLoc[h] = (pageIdx shl 8) or slotInPage
                        }
                        hCnt
                    }
                } else {
                    0
                }
                if (hits > 0) {
                    totalHits += hits
                }
                idx += count
            }
            return totalHits
        }
    }

    private val density = resources.displayMetrics.density
    private val padH = 2f * density
    private val cellGap = 1f * density

    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_main)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val labelMetrics = Paint.FontMetrics().also { labelPaint.getFontMetrics(it) }
    private val labelH = maxOf(32f * density, labelMetrics.bottom - labelMetrics.top + 6f * density)
    private val labelBaselineOffset = labelH * 0.5f - (labelMetrics.ascent + labelMetrics.descent) * 0.5f

    private var entries: List<GridEntry> = emptyList()
    private var mode: Int = MediaBrowserActivity.M_IMAGES
    private var span: Int = 4
    private var showFileNames: Boolean = false
    private var selectedKeys: Set<String> = emptySet()

    var onItemClick: ((MediaRow) -> Unit)? = null
    var onItemLongClick: ((MediaRow) -> Unit)? = null
    var onPinchSpanDelta: ((Int) -> Unit)? = null
    var onScrollChanged: (() -> Unit)? = null

    private var scrollYPos = 0f
    private var scrollDir = 0
    private val scroller = OverScroller(context)
    @Volatile private var highSpeed = false
    @Volatile private var isTouching = false
    @Volatile private var isExternalFast = false
    private var isPinching = false
    private var wasMultiTouch = false
    private var pinchScale = 1f
    private var lastMoveY = 0f
    private var lastMoveTimeNs = 0L

    private val dataGen = AtomicInteger(0)
    private val windowRef = AtomicReference<VisibleWindow?>(null)
    private val wakeSem = Semaphore(1)
    private val destroyed = AtomicBoolean(false)
    private val inFlightDecodes = ConcurrentHashMap<Long, Any>()
    private val failedHashes = ConcurrentHashMap.newKeySet<Long>()
    private val hiFailedKeys = ConcurrentHashMap.newKeySet<String>()
    private val hiRefreshPending = AtomicBoolean(false)
    private val hiRefreshRunnable = Runnable {
        hiRefreshPending.set(false)
        postInvalidateOnAnimation()
        signalLoader()
    }

    private val tier0 = AtlasPool(tileDim = 32, maxPages = 16)
    private val tier1 = AtlasPool(tileDim = 64, maxPages = 12)

    private val srcRect = Rect()
    private val dstRect = RectF()
    private val checkDstRect = RectF()

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint().apply {
        color = 0xFF263238.toInt()
        style = Paint.Style.FILL
    }
    private val selectOverlayPaint = Paint().apply {
        color = ContextCompat.getColor(context, R.color.select_bg)
        style = Paint.Style.FILL
    }
    private val dateBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.card_bg)
        style = Paint.Style.FILL
    }
    private val dateYmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_sub)
        textAlign = Paint.Align.CENTER
    }
    private val dateDayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_main)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val checkBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent)
        style = Paint.Style.FILL
    }
    private val checkTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val needTier0Buf = ArrayList<Long>(512)
    private val needTier1Buf = ArrayList<Long>(512)
    private val needDecodeBuf = ArrayList<MediaRow>(64)

    private var loaderThread: Thread? = null

    private fun startLoaderIfNeeded() {
        val cur = loaderThread
        if (cur != null && cur.isAlive && !destroyed.get()) return
        destroyed.set(false)
        val appCtx = context.applicationContext
        val t = Thread({
            while (!destroyed.get()) {
                try {
                    wakeSem.acquire()
                    wakeSem.drainPermits()
                } catch (_: InterruptedException) {
                    break
                }
                if (destroyed.get()) break
                val w = windowRef.get() ?: continue
                val snapshot = entries
                if (snapshot.isEmpty() || w.gen != dataGen.get()) continue

                val padBefore = when {
                    w.dir < 0 -> (span * 8).coerceAtLeast(48)
                    w.dir > 0 -> (span * 2).coerceAtLeast(16)
                    else -> (span * 4).coerceAtLeast(32)
                }
                val padAfter = when {
                    w.dir > 0 -> (span * 8).coerceAtLeast(48)
                    w.dir < 0 -> (span * 2).coerceAtLeast(16)
                    else -> (span * 4).coerceAtLeast(32)
                }
                val from = (w.firstIdx - padBefore).coerceAtLeast(0)
                val to = (w.lastIdx + padAfter).coerceAtMost(snapshot.size - 1)
                val visStart = w.firstIdx.coerceIn(0, snapshot.size - 1)
                val visEnd = w.lastIdx.coerceIn(visStart, snapshot.size - 1)

                // P1-D-1: 可視範囲 → 進行方向先読み → 逆方向少数行 の順で投入
                needTier0Buf.clear()
                for (i in visStart..visEnd) {
                    if (w.gen != dataGen.get()) break
                    val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                    val h = ThumbEngine.thumbHash(mode, item.row)
                    if (!tier0.contains(h) && !tier1.contains(h)) needTier0Buf.add(h)
                }
                if (needTier0Buf.isNotEmpty() && w.gen == dataGen.get()) {
                    val hits = tier0.fillBatch(needTier0Buf)
                    if (hits > 0) postInvalidateOnAnimation()
                    needTier0Buf.clear()
                }
                if (w.dir >= 0) {
                    for (i in (visEnd + 1)..to) {
                        if (w.gen != dataGen.get()) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0.contains(h) && !tier1.contains(h)) needTier0Buf.add(h)
                    }
                    for (i in (visStart - 1) downTo from) {
                        if (w.gen != dataGen.get()) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0.contains(h) && !tier1.contains(h)) needTier0Buf.add(h)
                    }
                } else {
                    for (i in (visStart - 1) downTo from) {
                        if (w.gen != dataGen.get()) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0.contains(h) && !tier1.contains(h)) needTier0Buf.add(h)
                    }
                    for (i in (visEnd + 1)..to) {
                        if (w.gen != dataGen.get()) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier0.contains(h) && !tier1.contains(h)) needTier0Buf.add(h)
                    }
                }
                if (needTier0Buf.isNotEmpty() && w.gen == dataGen.get()) {
                    val hits = tier0.fillBatch(needTier0Buf)
                    if (hits > 0) postInvalidateOnAnimation()
                }

                if (!w.highSpeed && w.gen == dataGen.get()) {
                    val visFrom = w.firstIdx.coerceAtLeast(0)
                    val visTo = (w.lastIdx + span * 2).coerceAtMost(snapshot.size - 1)
                    needTier1Buf.clear()
                    needDecodeBuf.clear()
                    for (i in visFrom..visTo) {
                        if (w.gen != dataGen.get()) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier1.contains(h)) {
                            needTier1Buf.add(h)
                        }
                    }
                    if (needTier1Buf.isNotEmpty() && w.gen == dataGen.get()) {
                        val hits = tier1.fillBatch(needTier1Buf)
                        if (hits > 0) postInvalidateOnAnimation()
                    }
                    for (i in visFrom..w.lastIdx.coerceAtMost(snapshot.size - 1)) {
                        if (w.gen != dataGen.get()) break
                        val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                        val h = ThumbEngine.thumbHash(mode, item.row)
                        if (!tier1.contains(h) && !failedHashes.contains(h) && !inFlightDecodes.containsKey(h)) {
                            needDecodeBuf.add(item.row)
                            if (needDecodeBuf.size >= 64) break
                        }
                    }
                    for (row in needDecodeBuf) {
                        val h = ThumbEngine.thumbHash(mode, row)
                        val token = Any()
                        if (inFlightDecodes.putIfAbsent(h, token) != null) continue
                        val genAtReq = w.gen
                        ThumbEngine.decodeAndCacheForAtlas(appCtx, mode, row) { saveFlags, fallbackBmp, discarded ->
                            if (!inFlightDecodes.remove(h, token)) return@decodeAndCacheForAtlas
                            if (!discarded && (saveFlags and ThumbEngine.SAVE_MICRO_OK) == 0 && !highSpeed && dataGen.get() == genAtReq) {
                                // H-04: Micro 保存失敗（Ultra のみ成功や両方失敗）は失敗集合に入れて無限再デコードを防止
                                failedHashes.add(h)
                            }
                            if (saveFlags != 0 || fallbackBmp != null) {
                                postInvalidateOnAnimation()
                            }
                            signalLoader()
                        }
                    }
                    if (span < 5 && w.gen == dataGen.get()) {
                        val hiTarget = if (span <= 2) 384 else 192
                        val hiItems = ArrayList<ThumbPrefetchItem>()
                        for (i in visFrom..w.lastIdx.coerceAtMost(snapshot.size - 1)) {
                            val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                            val row = item.row
                            val k = ThumbEngine.thumbKey(mode, row)
                            if (!hiFailedKeys.contains(k) && ThumbEngine.getCachedAtLeast(k, hiTarget) == null) {
                                val uri = row.cachedUri ?: (if (row.id >= 0) Media.uriFor(row.id, mode).also { row.cachedUri = it } else null)
                                hiItems.add(ThumbPrefetchItem(k, mode, uri, row.path, hiTarget))
                                if (hiItems.size >= 16) break
                            }
                        }
                        if (hiItems.isNotEmpty()) {
                            val genAtReq = w.gen
                            ThumbEngine.prefetch(appCtx, hiItems) { key, status ->
                                if (dataGen.get() != genAtReq) return@prefetch
                                when (status) {
                                    ThumbEngine.PREFETCH_FAILED -> hiFailedKeys.add(key)
                                    ThumbEngine.PREFETCH_OK -> if (hiRefreshPending.compareAndSet(false, true)) {
                                        postOnAnimation(hiRefreshRunnable)
                                    }
                                    // M-05: PREFETCH_DISCARDED（高速スクロール等によるキャンセル）は失敗扱いにしない
                                }
                            }
                        }
                    }
                }
            }
        }, "VirtualGridAtlas").apply {
            isDaemon = true
            start()
        }
        loaderThread = t
    }

    init {
        startLoaderIfNeeded()
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            lastMoveY = e.y
            lastMoveTimeNs = System.nanoTime()
            return true
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            val now = System.nanoTime()
            val dtMs = ((now - lastMoveTimeNs) / 1_000_000L).coerceAtLeast(1L)
            val vel = abs(distanceY) * 1000f / dtMs
            lastMoveY = e2.y
            lastMoveTimeNs = now

            val nextScroll = (scrollYPos + distanceY).coerceIn(0f, maxScrollY())
            if (nextScroll != scrollYPos) {
                scrollDir = if (nextScroll > scrollYPos) 1 else -1
                scrollYPos = nextScroll
                updateSpeedState(vel)
                updateVisibleWindow()
                onScrollChanged?.invoke()
                postInvalidateOnAnimation()
            }
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            val maxY = maxScrollY().toInt()
            if (maxY <= 0) return false
            val isFast = abs(velocityY) > height * 2.5f
            setHighSpeedMode(isFast)
            scroller.fling(
                0,
                scrollYPos.toInt(),
                0,
                (-velocityY).toInt(),
                0,
                0,
                0,
                maxY
            )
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

    fun setData(
        newEntries: List<GridEntry>,
        newMode: Int,
        newSpan: Int,
        newSelectedKeys: Set<String>,
        showNames: Boolean = false
    ) {
        entries = newEntries
        mode = newMode
        span = newSpan.coerceAtLeast(1)
        showFileNames = showNames
        selectedKeys = newSelectedKeys
        dataGen.incrementAndGet()
        inFlightDecodes.clear()
        failedHashes.clear()
        hiFailedKeys.clear()
        scrollYPos = scrollYPos.coerceIn(0f, maxScrollY())
        updateVisibleWindow()
        invalidate()
    }

    fun setSelectedKeys(keys: Set<String>) {
        selectedKeys = keys
        invalidate()
    }

    fun clearAtlas() {
        tier0.clear()
        tier1.clear()
        inFlightDecodes.clear()
        failedHashes.clear()
        hiFailedKeys.clear()
        dataGen.incrementAndGet()
        updateVisibleWindow()
        invalidate()
    }

    fun setExternalFastScrolling(fast: Boolean) {
        isExternalFast = fast
        setHighSpeedMode(fast)
        if (!fast) {
            updateVisibleWindow()
            invalidate()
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
        invalidate()
    }

    private fun cellSize(): Float {
        if (width <= 0 || span <= 0) return 0f
        return (width - padH * 2f) / span
    }

    private fun rowHeight(): Float {
        val cs = cellSize()
        if (cs <= 0f) return 0f
        return if (showFileNames) cs + labelH else cs
    }

    private fun totalRows(): Int {
        if (entries.isEmpty() || span <= 0) return 0
        return (entries.size + span - 1) / span
    }

    private fun maxScrollY(): Float {
        val rh = rowHeight()
        if (rh <= 0f || height <= 0) return 0f
        return (totalRows() * rh - height).coerceAtLeast(0f)
    }

    private fun hitTestRow(x: Float, y: Float): MediaRow? {
        val cs = cellSize()
        val rh = rowHeight()
        if (cs <= 0f || rh <= 0f || entries.isEmpty()) return null
        val col = kotlin.math.floor((x - padH) / cs).toInt()
        val row = kotlin.math.floor((y + scrollYPos) / rh).toInt()
        if (col !in 0 until span || row < 0) return null
        val idx = row * span + col
        val entry = entries.getOrNull(idx) as? GridEntry.MediaItem ?: return null
        return entry.row
    }

    private fun updateSpeedState(velPxPerSec: Float) {
        val h = height.coerceAtLeast(1)
        if (velPxPerSec > h * 2.5f) {
            setHighSpeedMode(true)
        } else if (velPxPerSec < h * 0.8f) {
            setHighSpeedMode(false)
        }
    }

    private fun setHighSpeedMode(fast: Boolean) {
        if (highSpeed == fast) return
        highSpeed = fast
        ThumbEngine.setFastScrolling(fast)
        ThumbEngine.setScrolling(fast)
        if (!fast) {
            inFlightDecodes.clear()
        }
    }

    private fun updateVisibleWindow() {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return
        val total = totalRows()
        val firstRow = (scrollYPos / rh).toInt().coerceIn(0, (total - 1).coerceAtLeast(0))
        val lastRow = ((scrollYPos + height) / rh).toInt().coerceIn(firstRow, (total - 1).coerceAtLeast(0))
        val firstIdx = (firstRow * span).coerceIn(0, entries.size - 1)
        val lastIdx = ((lastRow + 1) * span - 1).coerceIn(firstIdx, entries.size - 1)
        windowRef.set(VisibleWindow(firstIdx, lastIdx, dataGen.get(), highSpeed, scrollDir))
        signalLoader()
    }

    private fun signalLoader() {
        if (wakeSem.availablePermits() == 0) {
            wakeSem.release()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scrollYPos = scrollYPos.coerceIn(0f, maxScrollY())
        updateVisibleWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            inFlightDecodes.clear()
            updateVisibleWindow()
            invalidate()
        } else {
            setHighSpeedMode(false)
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
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                isTouching = false
                isPinching = false
                wasMultiTouch = false
            }
            return true
        }
        val handled = gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            isTouching = false
            if (scroller.isFinished && highSpeed && !isExternalFast) {
                setHighSpeedMode(false)
                updateVisibleWindow()
                invalidate()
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
            postInvalidateOnAnimation()
        } else if (highSpeed && !isPinching && !isTouching && !isExternalFast) {
            scrollDir = 0
            setHighSpeedMode(false)
            updateVisibleWindow()
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val list = entries
        if (list.isEmpty() || span <= 0 || width <= 0) return
        val cs = cellSize()
        val rh = rowHeight()
        if (cs <= 0f || rh <= 0f) return

        val total = totalRows()
        val firstRow = (scrollYPos / rh).toInt().coerceIn(0, (total - 1).coerceAtLeast(0))
        val lastRow = ((scrollYPos + height) / rh).toInt().coerceIn(firstRow, (total - 1).coerceAtLeast(0))

        val compactDate = span >= 8
        dateYmPaint.textSize = (if (compactDate) 7.5f else 10f) * density
        dateDayPaint.textSize = (if (compactDate) 12f else 18f) * density
        val maxTextW = (cs - cellGap * 2f - 4f * density).coerceAtLeast(8f)
        val selKeys = selectedKeys
        val hasSelection = selKeys.isNotEmpty()

        for (r in firstRow..lastRow) {
            val rowTop = r * rh - scrollYPos + cellGap
            val thumbBottom = rowTop + cs - cellGap * 2f
            for (c in 0 until span) {
                val idx = r * span + c
                if (idx >= list.size) break
                val left = padH + c * cs + cellGap
                val right = padH + (c + 1) * cs - cellGap
                dstRect.set(left, rowTop, right, thumbBottom)

                when (val entry = list[idx]) {
                    is GridEntry.DateTile -> {
                        canvas.drawRoundRect(dstRect, 4f * density, 4f * density, dateBgPaint)
                        val cx = (left + right) * 0.5f
                        val cy = (rowTop + thumbBottom) * 0.5f
                        canvas.drawText(entry.ym, cx, cy - 6f * density, dateYmPaint)
                        canvas.drawText(entry.day, cx, cy + 7f * density, dateDayPaint)
                        canvas.drawText(entry.dow, cx, cy + 17f * density, dateYmPaint)
                    }
                    is GridEntry.MediaItem -> {
                        val row = entry.row
                        val h = ThumbEngine.thumbHash(mode, row)
                        val l1Bmp = if (span < 5) {
                            ThumbEngine.getCachedAtLeast(ThumbEngine.thumbKey(mode, row), if (span <= 2) 384 else 192)
                        } else null
                        if (l1Bmp != null && !l1Bmp.isRecycled) {
                            val side = minOf(l1Bmp.width, l1Bmp.height)
                            val sx = (l1Bmp.width - side) / 2
                            val sy = (l1Bmp.height - side) / 2
                            srcRect.set(sx, sy, sx + side, sy + side)
                            canvas.drawBitmap(l1Bmp, srcRect, dstRect, tilePaint)
                        } else {
                            val drawn = tier1.drawTile(h, canvas, srcRect, dstRect, tilePaint) ||
                                tier0.drawTile(h, canvas, srcRect, dstRect, tilePaint)
                            if (!drawn) {
                                canvas.drawRect(dstRect, placeholderPaint)
                            }
                        }
                        if (showFileNames) {
                            val label = TextUtils.ellipsize(row.name, labelPaint, maxTextW, TextUtils.TruncateAt.END)
                            val baseline = thumbBottom + labelBaselineOffset
                            canvas.drawText(label, 0, label.length, (left + right) * 0.5f, baseline, labelPaint)
                        }
                        if (hasSelection && selKeys.contains(row.selectionKey)) {
                            canvas.drawRect(dstRect, selectOverlayPaint)
                            val cr = (cs * 0.14f).coerceIn(6f * density, 12f * density)
                            val ccx = right - cr - 3f * density
                            val ccy = rowTop + cr + 3f * density
                            canvas.drawCircle(ccx, ccy, cr, checkBgPaint)
                            canvas.drawLine(ccx - cr * 0.45f, ccy, ccx - cr * 0.1f, ccy + cr * 0.35f, checkTickPaint)
                            canvas.drawLine(ccx - cr * 0.1f, ccy + cr * 0.35f, ccx + cr * 0.45f, ccy - cr * 0.35f, checkTickPaint)
                        }
                    }
                }
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startLoaderIfNeeded()
        updateVisibleWindow()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(hiRefreshRunnable)
        hiRefreshPending.set(false)
        setHighSpeedMode(false)
        destroyed.set(true)
        wakeSem.release()
        loaderThread?.interrupt()
        loaderThread = null
        tier0.clear()
        tier1.clear()
        super.onDetachedFromWindow()
    }

    // ---- FastScrollTarget ----

    override fun canFastScroll(): Boolean = maxScrollY() > 24f * density

    override fun fastScrollItemCount(): Int = entries.size

    override fun fastScrollSpanCount(): Int = span

    override fun fastScrollFraction(): Float {
        val m = maxScrollY()
        if (m <= 0f) return 0f
        return (scrollYPos / m).coerceIn(0f, 1f)
    }

    override fun fastScrollToPosition(pos: Int) {
        setHighSpeedMode(true)
        scrollToItemIndex(pos)
    }

    override fun stopFastScroll() {
        scroller.forceFinished(true)
    }
}
