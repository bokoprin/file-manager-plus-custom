package com.shinsuke.filemanager

import android.app.RecoverableSecurityException
import android.app.WallpaperManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.OverScroller
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ViewerItem(
    val id: Long,
    val name: String,
    val path: String?,
    val uri: Uri?,
    val size: Long,
    val mtime: Long,
    val mime: String?
) {
    @Transient
    var cachedThumbKey: String? = null
}

object ViewerSession {
    val items = ArrayList<ViewerItem>()
    var startIndex: Int = 0
}

class ImageViewerActivity : AppCompatActivity() {

    private companion object {
        const val PAYLOAD_STATE = "state"
        const val FIT_THUMB_DIM = 384
    }

    private lateinit var rootView: View
    private lateinit var pager: RecyclerView
    private lateinit var layoutMgr: LinearLayoutManager
    private lateinit var adapter: ViewerAdapter
    private lateinit var scrubPreview: ImageView
    private lateinit var thumbStrip: RecyclerView
    private lateinit var thumbMgr: LinearLayoutManager
    private lateinit var thumbAdapter: ThumbStripAdapter
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var normalActions: View
    private lateinit var selectionActions: View
    private lateinit var tvScrubCounter: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvCounter: TextView
    private lateinit var tvInfo: TextView

    private val items = ArrayList<ViewerItem>()
    private val selectedItems = LinkedHashMap<String, ViewerItem>()
    private var currentPos = 0
    private var barsVisible = true
    private var maxDim = 2048
    @Volatile private var draggingStrip = false
    @Volatile private var hiddenScrubbing = false
    private var lastDir = 0
    private var scrubStepCount = 0
    private var scrubSpeed = 1
    private val scrubGeneration = AtomicLong(0L)
    private val infoGen = AtomicInteger(0)

    // Gesture arbitration & inertia fling state for bottom fullscreen scrub & vertical speed slide
    private var gestureCandidate = false
    private var canHiddenScrubCandidate = false
    private var canSpeedSlideCandidate = false
    private var speedSliding = false
    private var speedSlideStartY = 0f
    private var speedSlideStartVal = 1
    private var speedStepPx = 1f
    private var consumeUntilUp = false
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var scrubDownX = 0f
    private var scrubDownY = 0f
    private var lastTouchX = 0f
    private var hiddenScrollX = 0f
    private var lastFlingX = 0
    private var scrubInitialPos = RecyclerView.NO_POSITION
    private var scrubZoneHeightPx = 0f
    private var touchSlopPx = 0f
    private var thumbSpanPx = 1f
    private var minFlingVelocityPx = 0
    private var maxFlingVelocityPx = 0
    private lateinit var hiddenScroller: OverScroller
    private var velocityTracker: VelocityTracker? = null
    @Volatile private var hiddenFlinging = false

    // Gesture & custom inertia fling state for bottom thumbStrip scaled drag/fling
    @Volatile private var stripDragging = false
    private var stripPointerId = MotionEvent.INVALID_POINTER_ID
    private var stripDownX = 0f
    private var stripDownY = 0f
    private var stripLastX = 0f
    private var stripLastFlingX = 0
    private var stripFlingSpeed = 1
    private lateinit var stripScroller: OverScroller
    private var stripVelocityTracker: VelocityTracker? = null
    @Volatile private var stripFlinging = false

    private val barLoc = IntArray(2)
    private val hideSpeedBadgeRunnable = Runnable {
        if (::tvScrubCounter.isInitialized && !isScrubbing() && !speedSliding) {
            hideScrubCounter()
        }
    }

    private var pendingDeleteKeys: Set<String> = emptySet()
    private var isDeleting = false
    private var isSettingWallpaper = false
    private var wallpaperDialog: AlertDialog? = null

    private val viewerLifoQueue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = super.offerFirst(e)
        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean =
            super.offerFirst(e, timeout, unit)
        override fun take(): Runnable = super.takeFirst()
        override fun poll(): Runnable? = super.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): Runnable? = super.pollFirst(timeout, unit)
    }
    private val viewerExec = ThreadPoolExecutor(3, 3, 30L, TimeUnit.SECONDS, viewerLifoQueue)
    private val viewerGen = AtomicInteger(0)

    private val currentMidQueue = LinkedBlockingDeque<Runnable>()
    private val currentMidExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, currentMidQueue)
    private val currentMidSlot = LatestSlotExecutor(currentMidExec)
    private val prefetchMidQueue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = super.offerFirst(e)
        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean =
            super.offerFirst(e, timeout, unit)
        override fun take(): Runnable = super.takeFirst()
        override fun poll(): Runnable? = super.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): Runnable? = super.pollFirst(timeout, unit)
    }
    private val prefetchMidExec = ThreadPoolExecutor(3, 3, 30L, TimeUnit.SECONDS, prefetchMidQueue)
    private val midGen = AtomicInteger(0)
    // M-09 / M-R04: 上限付き LRU だが、未完了デコード（inFlight）が参照中のエントリは追い出さない
    private val decodeKeyToItem: MutableMap<String, ViewerItem> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, ViewerItem>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ViewerItem>?): Boolean {
                if (size <= 512 || eldest == null) return false
                val k = eldest.key
                return !fullCoordinator.isInFlight(k) &&
                    !midCoordinator.isInFlight(k) &&
                    !fitCoordinator.isInFlight(k)
            }
        }
    )

    private val fullCache = object : LruCache<String, Bitmap>(40 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val midCache = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val fitCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val fitQueue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = super.offerFirst(e)
        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean =
            super.offerFirst(e, timeout, unit)
        override fun take(): Runnable = super.takeFirst()
        override fun poll(): Runnable? = super.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): Runnable? = super.pollFirst(timeout, unit)
    }
    private val fitExec = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, fitQueue)
    private lateinit var scrubPredictor: ScrubPredictor
    private val prepLatencyTracker = PrepLatencyTracker(64)
    private var framePeriodSec = 1f / 60f
    private var pendingScrubPosF = Float.NaN
    private var pendingScrubPos = RecyclerView.NO_POSITION
    private var pendingScrubFromStrip = false
    private var scrubFrameScheduled = false
    private val scrubFrameRunnable = Runnable {
        scrubFrameScheduled = false
        applyPendingScrubFrame()
    }
    private val fullCoordinator = CoalescedDecodeCoordinator<Bitmap>(
        decode = { dKey ->
            val item = decodeKeyToItem[dKey] ?: return@CoalescedDecodeCoordinator null
            fullCache.get(dKey) ?: decodeItem(applicationContext, item)
        },
        onCacheWrite = { dKey, bmp -> fullCache.put(dKey, bmp) }
    )
    private val midCoordinator = CoalescedDecodeCoordinator<Bitmap>(
        decode = { dKey ->
            val item = decodeKeyToItem[dKey] ?: return@CoalescedDecodeCoordinator null
            val t0 = System.nanoTime()
            val res = midCache.get(dKey) ?: decodeMid(applicationContext, item)
            if (res != null) prepLatencyTracker.recordUs((System.nanoTime() - t0) / 1000L)
            res
        },
        onCacheWrite = { dKey, bmp -> midCache.put(dKey, bmp) }
    )
    private val fitCoordinator = CoalescedDecodeCoordinator<Bitmap>(
        decode = { dKey ->
            val item = decodeKeyToItem[dKey] ?: return@CoalescedDecodeCoordinator null
            val t0 = System.nanoTime()
            val res = fitCache.get(dKey) ?: decodeFitThumb(applicationContext, item, FIT_THUMB_DIM)
            if (res != null) prepLatencyTracker.recordUs((System.nanoTime() - t0) / 1000L)
            res
        },
        onCacheWrite = { dKey, bmp -> fitCache.put(dKey, bmp) }
    )
    private var lastPredictedFitKeys: Set<String> = emptySet()
    private var pendingPreDrawDismiss: android.view.ViewTreeObserver.OnPreDrawListener? = null
    private var pendingPreDrawView: View? = null

    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        isDeleting = false
        val keys = pendingDeleteKeys
        pendingDeleteKeys = emptySet()
        if (res.resultCode == RESULT_OK && keys.isNotEmpty()) {
            applyDeletedKeys(keys)
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            clearSelection()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_viewer)
        onBackPressedDispatcher.addCallback(this, backCallback)

        val dm = resources.displayMetrics
        maxDim = maxOf(dm.widthPixels, dm.heightPixels, 1920).coerceAtMost(2560)
        scrubZoneHeightPx = 104f * dm.density
        val vc = ViewConfiguration.get(this)
        touchSlopPx = vc.scaledTouchSlop.toFloat()
        minFlingVelocityPx = vc.scaledMinimumFlingVelocity
        maxFlingVelocityPx = vc.scaledMaximumFlingVelocity
        thumbSpanPx = (58f * dm.density).coerceAtLeast(1f)
        speedStepPx = (32f * dm.density).coerceAtLeast(1f)
        hiddenScroller = OverScroller(this)
        stripScroller = OverScroller(this)
        scrubSpeed = Prefs.viewerScrubSpeed

        items.addAll(ViewerSession.items)
        if (items.isEmpty()) {
            finish()
            return
        }
        scrubPredictor = ScrubPredictor(items.size)
        refreshFramePeriod()
        val restoredPos = savedInstanceState?.getInt("viewer_pos", ViewerSession.startIndex) ?: ViewerSession.startIndex
        currentPos = restoredPos.coerceIn(0, items.size - 1)

        rootView = findViewById(android.R.id.content)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        normalActions = findViewById(R.id.normalActions)
        selectionActions = findViewById(R.id.selectionActions)
        tvScrubCounter = findViewById(R.id.tvScrubCounter)
        tvTitle = findViewById(R.id.tvTitle)
        tvCounter = findViewById(R.id.tvCounter)
        tvInfo = findViewById(R.id.tvInfo)
        pager = findViewById(R.id.pager)
        scrubPreview = findViewById(R.id.scrubPreview)
        thumbStrip = findViewById(R.id.thumbStrip)

        layoutMgr = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        pager.layoutManager = layoutMgr
        pager.itemAnimator = null
        PagerSnapHelper().attachToRecyclerView(pager)
        adapter = ViewerAdapter()
        pager.adapter = adapter
        layoutMgr.scrollToPositionWithOffset(currentPos, 0)

        thumbMgr = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        thumbStrip.layoutManager = thumbMgr
        thumbAdapter = ThumbStripAdapter()
        thumbStrip.adapter = thumbAdapter
        thumbStrip.post {
            val thumbSizePx = (58f * resources.displayMetrics.density).toInt()
            val pad = ((thumbStrip.width - thumbSizePx) / 2).coerceAtLeast(0)
            thumbStrip.setPadding(pad, thumbStrip.paddingTop, pad, thumbStrip.paddingBottom)
            scrollThumbToCenter(currentPos, smooth = false)
        }

        pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val pos = layoutMgr.findFirstCompletelyVisibleItemPosition()
                    if (pos != RecyclerView.NO_POSITION) {
                        if (pos != currentPos) {
                            val old = currentPos
                            lastDir = if (pos > old) 1 else -1
                            currentPos = pos
                            updateOverlayInfo()
                            prefetchAround(pos, lastDir)
                            thumbAdapter.notifyItemChanged(old, PAYLOAD_STATE)
                            thumbAdapter.notifyItemChanged(pos, PAYLOAD_STATE)
                            scrollThumbToCenter(pos, smooth = true)
                        }
                        // P0-3: IDLE確定時は位置変化の有無にかかわらず必ず現在位置の高解像度化を保証する
                        ensureCurrentFull(pos)
                    }
                }
            }
        })

        thumbStrip.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && stripFlinging) {
                    stopAndFinishStripFling()
                }
                if (scrubSpeed <= 1) return false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        stripDragging = false
                        stripPointerId = ev.getPointerId(0)
                        stripDownX = ev.x
                        stripDownY = ev.y
                        stripLastX = ev.x
                        stripVelocityTracker?.recycle()
                        stripVelocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        stripPointerId = MotionEvent.INVALID_POINTER_ID
                        stripVelocityTracker?.recycle()
                        stripVelocityTracker = null
                    }
                    MotionEvent.ACTION_MOVE -> {
                        stripVelocityTracker?.addMovement(ev)
                        val pIdx = ev.findPointerIndex(stripPointerId)
                        if (pIdx >= 0) {
                            val x = ev.getX(pIdx)
                            val dx = x - stripDownX
                            val dy = ev.getY(pIdx) - stripDownY
                            if (kotlin.math.abs(dy) > touchSlopPx && kotlin.math.abs(dy) >= kotlin.math.abs(dx)) {
                                stripPointerId = MotionEvent.INVALID_POINTER_ID
                                stripVelocityTracker?.recycle()
                                stripVelocityTracker = null
                            } else if (kotlin.math.abs(dx) > touchSlopPx && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                                stripDragging = true
                                stripLastX = x
                                scrubStepCount = 0
                                clearFullDecodeQueue()
                                showScrubPreview(currentPos)
                                rv.parent?.requestDisallowInterceptTouchEvent(true)
                                return true
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        stripPointerId = MotionEvent.INVALID_POINTER_ID
                        stripVelocityTracker?.recycle()
                        stripVelocityTracker = null
                    }
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, ev: MotionEvent) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        stripVelocityTracker?.addMovement(ev)
                        val pIdx = ev.findPointerIndex(stripPointerId)
                        if (pIdx >= 0) {
                            val x = ev.getX(pIdx)
                            val scaledDx = kotlin.math.round((stripLastX - x) * scrubSpeed).toInt()
                            stripLastX = x
                            if (scaledDx != 0) {
                                rv.scrollBy(scaledDx, 0)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        stripVelocityTracker?.addMovement(ev)
                        stripVelocityTracker?.computeCurrentVelocity(1000, maxFlingVelocityPx.toFloat())
                        val vx = stripVelocityTracker?.getXVelocity(stripPointerId) ?: 0f
                        stripVelocityTracker?.recycle()
                        stripVelocityTracker = null
                        stripDragging = false
                        stripPointerId = MotionEvent.INVALID_POINTER_ID
                        if (kotlin.math.abs(vx) >= minFlingVelocityPx && items.size > 1) {
                            stripScroller.abortAnimation()
                            stripLastFlingX = 0
                            stripFlingSpeed = scrubSpeed
                            stripScroller.fling(
                                0,
                                0,
                                (-vx).toInt(),
                                0,
                                Int.MIN_VALUE / 4,
                                Int.MAX_VALUE / 4,
                                0,
                                0
                            )
                            stripFlinging = true
                            rv.removeCallbacks(stripFlingRunnable)
                            rv.postOnAnimation(stripFlingRunnable)
                        } else if (!draggingStrip) {
                            finishScrub()
                        }
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        stripVelocityTracker?.recycle()
                        stripVelocityTracker = null
                        stripDragging = false
                        stripPointerId = MotionEvent.INVALID_POINTER_ID
                        if (!draggingStrip && !stripFlinging) {
                            finishScrub()
                        }
                    }
                }
            }

            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })

        thumbStrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                val wasDragging = draggingStrip
                draggingStrip = newState != RecyclerView.SCROLL_STATE_IDLE
                if (draggingStrip && !wasDragging) {
                    scrubStepCount = 0
                    scrubPredictor.reset()
                    clearFullDecodeQueue()
                    showScrubPreview(currentPos)
                } else if (!draggingStrip && wasDragging && !stripDragging && !stripFlinging) {
                    finishScrub()
                }
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!draggingStrip && !stripDragging && !stripFlinging) return
                val centerX = rv.width / 2f
                var bestPos = RecyclerView.NO_POSITION
                var bestDist = Float.MAX_VALUE
                var bestChildCenter = centerX
                for (i in 0 until rv.childCount) {
                    val child = rv.getChildAt(i)
                    val childCenter = (child.left + child.right) * 0.5f
                    val dist = kotlin.math.abs(childCenter - centerX)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestChildCenter = childCenter
                        bestPos = rv.getChildAdapterPosition(child)
                    }
                }
                if (bestPos != RecyclerView.NO_POSITION) {
                    val frac = ((centerX - bestChildCenter) / thumbSpanPx).coerceIn(-0.49f, 0.49f)
                    val posF = (bestPos + frac).coerceIn(0f, (items.size - 1).coerceAtLeast(0).toFloat())
                    scrubPredictor.record(posF, System.nanoTime())
                    scheduleScrubFrame(posF, bestPos, fromStrip = true)
                }
            }
        })

        findViewById<View>(R.id.btnBack).setOnClickListener {
            if (isSelecting()) clearSelection() else finish()
        }
        findViewById<View>(R.id.btnShare).setOnClickListener { shareCurrent() }
        findViewById<View>(R.id.btnWallpaper).setOnClickListener { showWallpaperMenu() }
        findViewById<View>(R.id.btnOpenExternal).setOnClickListener { openExternalCurrent() }
        findViewById<View>(R.id.btnDelete).setOnClickListener { deleteCurrent() }
        findViewById<View>(R.id.btnSelCopy).setOnClickListener { copyOrMoveSelected(move = false) }
        findViewById<View>(R.id.btnSelMove).setOnClickListener { copyOrMoveSelected(move = true) }
        findViewById<View>(R.id.btnSelDelete).setOnClickListener { deleteSelected() }
        findViewById<View>(R.id.btnSelClear).setOnClickListener { clearSelection() }

        updateOverlayInfo()
        prefetchAround(currentPos, 0)
    }

    private fun isScrubbing(): Boolean =
        draggingStrip || stripDragging || stripFlinging || hiddenScrubbing

    private fun hideScrubCounter() {
        if (::rootView.isInitialized) {
            rootView.removeCallbacks(hideSpeedBadgeRunnable)
        }
        if (::tvScrubCounter.isInitialized) {
            tvScrubCounter.visibility = View.GONE
            tvScrubCounter.translationY = 0f
        }
    }

    private fun updateScrubCounterText() {
        tvCounter.text = if (scrubSpeed > 1) {
            "${currentPos + 1} / ${items.size}  ${scrubSpeed}x"
        } else {
            "${currentPos + 1} / ${items.size}"
        }
    }

    private fun applySpeedSlide(y: Float) {
        val dy = speedSlideStartY - y
        val steps = (dy / speedStepPx).toInt()
        val next = (speedSlideStartVal + steps).coerceIn(1, 5)
        if (next == scrubSpeed) return
        scrubSpeed = next
        updateScrubCounterText()
        tvScrubCounter.text = "速度 ${scrubSpeed}x"
        rootView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun finishSpeedSlide(commit: Boolean) {
        if (!speedSliding) return
        if (commit) {
            Prefs.viewerScrubSpeed = scrubSpeed
        } else {
            scrubSpeed = speedSlideStartVal
            updateScrubCounterText()
        }
        speedSliding = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        hideScrubCounter()
    }

    private fun resetScrubSpeedToOne() {
        gestureCandidate = false
        canHiddenScrubCandidate = false
        canSpeedSlideCandidate = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        recycleVelocityTracker()

        scrubSpeed = 1
        Prefs.viewerScrubSpeed = 1
        updateScrubCounterText()
        rootView.removeCallbacks(hideSpeedBadgeRunnable)
        tvScrubCounter.text = "速度 1x"
        tvScrubCounter.translationY = if (barsVisible) -bottomBar.height.toFloat() else 0f
        tvScrubCounter.visibility = View.VISIBLE
        rootView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        rootView.postDelayed(hideSpeedBadgeRunnable, 700L)
    }

    private fun isTouchOnBars(ev: MotionEvent): Boolean {
        if (!barsVisible) return false
        val rx = ev.rawX
        val ry = ev.rawY
        if (topBar.visibility == View.VISIBLE) {
            topBar.getLocationOnScreen(barLoc)
            if (rx >= barLoc[0] && rx <= barLoc[0] + topBar.width &&
                ry >= barLoc[1] && ry <= barLoc[1] + topBar.height
            ) {
                return true
            }
        }
        if (bottomBar.visibility == View.VISIBLE) {
            bottomBar.getLocationOnScreen(barLoc)
            if (rx >= barLoc[0] && rx <= barLoc[0] + bottomBar.width &&
                ry >= barLoc[1] && ry <= barLoc[1] + bottomBar.height
            ) {
                return true
            }
        }
        return false
    }

    private fun stopStripFling() {
        stripFlinging = false
        if (::thumbStrip.isInitialized) {
            thumbStrip.removeCallbacks(stripFlingRunnable)
        }
        if (::stripScroller.isInitialized) {
            stripScroller.abortAnimation()
        }
    }

    private fun stopAndFinishStripFling() {
        if (!stripFlinging) return
        stopStripFling()
        if (!draggingStrip && !stripDragging && !hiddenScrubbing) {
            finishScrub()
        }
    }

    private val stripFlingRunnable = object : Runnable {
        override fun run() {
            if (!stripFlinging) return
            if (isFinishing || isDestroyed || isDeleting || items.size <= 1) {
                stopAndFinishStripFling()
                return
            }
            if (stripScroller.computeScrollOffset()) {
                val currX = stripScroller.currX
                val delta = (currX - stripLastFlingX) * stripFlingSpeed
                stripLastFlingX = currX
                if (delta != 0) {
                    val dir = if (delta > 0) 1 else -1
                    if (!thumbStrip.canScrollHorizontally(dir)) {
                        stripScroller.abortAnimation()
                    } else {
                        thumbStrip.scrollBy(delta, 0)
                    }
                }
                if (!stripScroller.isFinished) {
                    thumbStrip.postOnAnimation(this)
                    return
                }
            }
            stripFlinging = false
            if (!draggingStrip && !stripDragging && !hiddenScrubbing) {
                finishScrub()
            }
        }
    }

    private fun maxHiddenScrollX(): Float = ((items.size - 1).coerceAtLeast(0)) * thumbSpanPx

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun stopHiddenFling() {
        hiddenFlinging = false
        if (::rootView.isInitialized) {
            rootView.removeCallbacks(hiddenFlingRunnable)
        }
        if (::hiddenScroller.isInitialized) {
            hiddenScroller.abortAnimation()
        }
    }

    private val hiddenFlingRunnable = object : Runnable {
        override fun run() {
            if (!hiddenFlinging) return
            if (hiddenScroller.computeScrollOffset()) {
                val currX = hiddenScroller.currX
                val delta = (currX - lastFlingX) * scrubSpeed.toFloat()
                lastFlingX = currX
                val nextScrollX = (hiddenScrollX + delta).coerceIn(0f, maxHiddenScrollX())
                if (delta != 0f && nextScrollX == hiddenScrollX) {
                    hiddenScroller.abortAnimation()
                } else {
                    hiddenScrollX = nextScrollX
                    applyHiddenScrollPosition()
                    if (!hiddenScroller.isFinished) {
                        rootView.postOnAnimation(this)
                        return
                    }
                }
            }
            hiddenFlinging = false
            hiddenScrubbing = false
            hideScrubCounter()
            finishScrub()
        }
    }

    private fun refreshFramePeriod() {
        val hz = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.refreshRate ?: 60f
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.refreshRate
        }
        framePeriodSec = 1f / hz.coerceIn(30f, 240f)
    }

    private fun flushPendingScrubFrame() {
        val pos = pendingScrubPos
        if (pos == RecyclerView.NO_POSITION || pos !in items.indices) return
        val fromStrip = pendingScrubFromStrip
        pendingScrubPos = RecyclerView.NO_POSITION
        pendingScrubPosF = Float.NaN
        if (pos != currentPos) {
            val old = currentPos
            lastDir = if (pos > old) 1 else -1
            currentPos = pos
            if (fromStrip) {
                thumbAdapter.notifyItemChanged(old, PAYLOAD_STATE)
                thumbAdapter.notifyItemChanged(pos, PAYLOAD_STATE)
            }
        }
    }

    private fun scheduleScrubFrame(posF: Float, pos: Int, fromStrip: Boolean) {
        pendingScrubPosF = posF
        pendingScrubPos = pos
        pendingScrubFromStrip = fromStrip
        if (!scrubFrameScheduled && ::rootView.isInitialized) {
            scrubFrameScheduled = true
            rootView.postOnAnimation(scrubFrameRunnable)
        }
    }

    private fun cancelPendingScrubFrame() {
        scrubFrameScheduled = false
        pendingScrubPos = RecyclerView.NO_POSITION
        pendingScrubPosF = Float.NaN
        if (::rootView.isInitialized) {
            rootView.removeCallbacks(scrubFrameRunnable)
        }
    }

    private fun applyPendingScrubFrame() {
        val pos = pendingScrubPos
        val posF = pendingScrubPosF
        val fromStrip = pendingScrubFromStrip
        pendingScrubPos = RecyclerView.NO_POSITION
        if (pos == RecyclerView.NO_POSITION || pos !in items.indices) return
        if (!isScrubbing() && !hiddenFlinging) return
        if (pos != currentPos) {
            val old = currentPos
            lastDir = if (pos > old) 1 else -1
            currentPos = pos
            showScrubPreview(pos)
            if (fromStrip) {
                updateScrubCounterText()
                thumbAdapter.notifyItemChanged(old, PAYLOAD_STATE)
                thumbAdapter.notifyItemChanged(pos, PAYLOAD_STATE)
            } else {
                tvScrubCounter.text = "${pos + 1} / ${items.size}"
            }
            scrubStepCount++
        }
        val velAbs = kotlin.math.abs(scrubPredictor.currentVelocity())
        val isFast = velAbs >= 30f
        if (!posF.isNaN()) {
            val p95 = prepLatencyTracker.p95Sec(0.02f)
            val predicted = scrubPredictor.predictIndices(posF, framePeriodSec, p95, highSpeed = isFast, maxCandidates = 16)
            prefetchPredictedFitThumbs(predicted)
            if (!isFast || scrubStepCount % 3 == 0) {
                prefetchMidPredicted(predicted, pos, lastDir, highSpeed = isFast)
            }
            if (!isFast && scrubStepCount % 4 == 0) {
                prefetchThumbnails(pos, lastDir, 32, 8)
            }
        }
    }

    private fun applyHiddenScrollPosition() {
        if (items.isEmpty()) return
        val posF = (hiddenScrollX / thumbSpanPx).coerceIn(0f, (items.size - 1).toFloat())
        val newPos = kotlin.math.round(posF).toInt().coerceIn(0, items.size - 1)
        scrubPredictor.record(posF, System.nanoTime())
        scheduleScrubFrame(posF, newPos, fromStrip = false)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN && stripFlinging) {
            stopAndFinishStripFling()
        }
        if (consumeUntilUp) {
            when (action) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    consumeUntilUp = false
                    return true
                }
                MotionEvent.ACTION_DOWN -> {
                    consumeUntilUp = false
                }
                else -> return true
            }
        }

        if (items.size <= 1) {
            if (hiddenScrubbing || hiddenFlinging || stripFlinging || stripDragging || gestureCandidate || speedSliding) {
                stopHiddenFling()
                stopStripFling()
                stripDragging = false
                stripPointerId = MotionEvent.INVALID_POINTER_ID
                recycleVelocityTracker()
                hiddenScrubbing = false
                gestureCandidate = false
                canHiddenScrubCandidate = false
                canSpeedSlideCandidate = false
                speedSliding = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                hideScrubCounter()
                finishScrub()
            }
            return super.dispatchTouchEvent(ev)
        }

        if (isSelecting()) {
            if (hiddenScrubbing || hiddenFlinging || gestureCandidate || speedSliding) {
                stopHiddenFling()
                recycleVelocityTracker()
                hiddenScrubbing = false
                gestureCandidate = false
                canHiddenScrubCandidate = false
                canSpeedSlideCandidate = false
                speedSliding = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                hideScrubCounter()
                finishScrub()
            }
            return super.dispatchTouchEvent(ev)
        }

        if (barsVisible && (hiddenScrubbing || hiddenFlinging)) {
            stopHiddenFling()
            recycleVelocityTracker()
            hiddenScrubbing = false
            canHiddenScrubCandidate = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            hideScrubCounter()
            finishScrub()
        }

        var resumeScrollBaseX = Float.NaN
        if (hiddenFlinging) {
            if (action != MotionEvent.ACTION_DOWN) {
                return true
            }
            resumeScrollBaseX = hiddenScrollX.coerceIn(0f, maxHiddenScrollX())
            stopHiddenFling()
            hiddenScrubbing = false
            gestureCandidate = false
            canHiddenScrubCandidate = false
            canSpeedSlideCandidate = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            hideScrubCounter()
            finishScrub()
        }

        if (speedSliding) {
            when (action) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    finishSpeedSlide(commit = false)
                    consumeUntilUp = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val pIdx = ev.findPointerIndex(activePointerId)
                    if (pIdx >= 0) {
                        applySpeedSlide(ev.getY(pIdx))
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val pIdx = ev.findPointerIndex(activePointerId)
                    if (pIdx >= 0) {
                        applySpeedSlide(ev.getY(pIdx))
                    }
                    finishSpeedSlide(commit = true)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    finishSpeedSlide(commit = false)
                    return true
                }
            }
            return true
        }

        if (!hiddenScrubbing) {
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    canHiddenScrubCandidate = !barsVisible && !isCurrentZoomed() && ev.y >= (rootView.height - scrubZoneHeightPx)
                    canSpeedSlideCandidate = !isCurrentZoomed() && !isTouchOnBars(ev)
                    gestureCandidate = canHiddenScrubCandidate || canSpeedSlideCandidate
                    if (gestureCandidate) {
                        activePointerId = ev.getPointerId(0)
                        scrubDownX = ev.x
                        scrubDownY = ev.y
                        lastTouchX = ev.x
                        if (canHiddenScrubCandidate) {
                            hiddenScrollX = if (!resumeScrollBaseX.isNaN()) {
                                resumeScrollBaseX
                            } else {
                                (currentPos * thumbSpanPx).coerceIn(0f, maxHiddenScrollX())
                            }
                            recycleVelocityTracker()
                            velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    gestureCandidate = false
                    canHiddenScrubCandidate = false
                    canSpeedSlideCandidate = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    recycleVelocityTracker()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gestureCandidate) {
                        if (ev.pointerCount > 1 || isCurrentZoomed()) {
                            gestureCandidate = false
                            canHiddenScrubCandidate = false
                            canSpeedSlideCandidate = false
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                            recycleVelocityTracker()
                        } else {
                            if (canHiddenScrubCandidate) {
                                velocityTracker?.addMovement(ev)
                            }
                            val pIdx = ev.findPointerIndex(activePointerId)
                            if (pIdx >= 0) {
                                val x = ev.getX(pIdx)
                                val y = ev.getY(pIdx)
                                val dx = x - scrubDownX
                                val dy = y - scrubDownY
                                val absDx = kotlin.math.abs(dx)
                                val absDy = kotlin.math.abs(dy)
                                if (canHiddenScrubCandidate && absDx > touchSlopPx && absDx > absDy) {
                                    hiddenScrubbing = true
                                    gestureCandidate = false
                                    canHiddenScrubCandidate = false
                                    canSpeedSlideCandidate = false
                                    scrubStepCount = 0
                                    scrubInitialPos = currentPos
                                    clearFullDecodeQueue()
                                    hiddenScrollX = (hiddenScrollX - dx * scrubSpeed).coerceIn(0f, maxHiddenScrollX())
                                    lastTouchX = x
                                    showScrubPreview(currentPos)
                                    rootView.removeCallbacks(hideSpeedBadgeRunnable)
                                    tvScrubCounter.translationY = 0f
                                    tvScrubCounter.text = "${currentPos + 1} / ${items.size}"
                                    tvScrubCounter.visibility = View.VISIBLE
                                    // Cancel child touch sequence cleanly
                                    val cancel = MotionEvent.obtain(ev).apply { this.action = MotionEvent.ACTION_CANCEL }
                                    super.dispatchTouchEvent(cancel)
                                    cancel.recycle()
                                    applyHiddenScrollPosition()
                                    return true
                                } else if (canSpeedSlideCandidate && absDy > touchSlopPx * 2f && absDy > absDx * 1.5f) {
                                    speedSliding = true
                                    gestureCandidate = false
                                    canHiddenScrubCandidate = false
                                    canSpeedSlideCandidate = false
                                    recycleVelocityTracker()
                                    speedSlideStartY = scrubDownY
                                    speedSlideStartVal = scrubSpeed
                                    rootView.removeCallbacks(hideSpeedBadgeRunnable)
                                    tvScrubCounter.text = "速度 ${scrubSpeed}x"
                                    tvScrubCounter.translationY = if (barsVisible) -bottomBar.height.toFloat() else 0f
                                    tvScrubCounter.visibility = View.VISIBLE
                                    applySpeedSlide(y)
                                    // Cancel child touch sequence cleanly
                                    val cancel = MotionEvent.obtain(ev).apply { this.action = MotionEvent.ACTION_CANCEL }
                                    super.dispatchTouchEvent(cancel)
                                    cancel.recycle()
                                    return true
                                } else if (absDx > touchSlopPx && absDx >= absDy) {
                                    gestureCandidate = false
                                    canHiddenScrubCandidate = false
                                    canSpeedSlideCandidate = false
                                    activePointerId = MotionEvent.INVALID_POINTER_ID
                                    recycleVelocityTracker()
                                }
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    gestureCandidate = false
                    canHiddenScrubCandidate = false
                    canSpeedSlideCandidate = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    recycleVelocityTracker()
                }
            }
            return super.dispatchTouchEvent(ev)
        } else {
            when (action) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    hiddenScrubbing = false
                    consumeUntilUp = true
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    recycleVelocityTracker()
                    hideScrubCounter()
                    finishScrub()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val pIdx = ev.findPointerIndex(activePointerId)
                    if (pIdx >= 0) {
                        val x = ev.getX(pIdx)
                        val stepDx = x - lastTouchX
                        lastTouchX = x
                        hiddenScrollX = (hiddenScrollX - stepDx * scrubSpeed).coerceIn(0f, maxHiddenScrollX())
                        applyHiddenScrollPosition()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    velocityTracker?.addMovement(ev)
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocityPx.toFloat())
                    val vx = velocityTracker?.getXVelocity(activePointerId) ?: 0f
                    recycleVelocityTracker()
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (kotlin.math.abs(vx) >= minFlingVelocityPx && items.size > 1) {
                        hiddenScroller.abortAnimation()
                        lastFlingX = 0
                        hiddenScroller.fling(
                            0,
                            0,
                            (-vx).toInt(),
                            0,
                            Int.MIN_VALUE / 4,
                            Int.MAX_VALUE / 4,
                            0,
                            0
                        )
                        hiddenFlinging = true
                        rootView.removeCallbacks(hiddenFlingRunnable)
                        rootView.postOnAnimation(hiddenFlingRunnable)
                    } else {
                        hiddenScrubbing = false
                        hideScrubCounter()
                        finishScrub()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    stopHiddenFling()
                    recycleVelocityTracker()
                    hiddenScrubbing = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    hideScrubCounter()
                    finishScrub()
                    return true
                }
            }
            return true
        }
    }

    override fun onPause() {
        val wasScrubbing = hiddenFlinging || hiddenScrubbing || stripFlinging || stripDragging
        stopHiddenFling()
        stopStripFling()
        recycleVelocityTracker()
        hiddenScrubbing = false
        gestureCandidate = false
        canHiddenScrubCandidate = false
        canSpeedSlideCandidate = false
        consumeUntilUp = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        stripVelocityTracker?.recycle()
        stripVelocityTracker = null
        stripDragging = false
        stripPointerId = MotionEvent.INVALID_POINTER_ID
        if (speedSliding) {
            Prefs.viewerScrubSpeed = scrubSpeed
        }
        speedSliding = false
        if (::tvScrubCounter.isInitialized) {
            hideScrubCounter()
        }
        if (wasScrubbing) {
            finishScrub()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        refreshFramePeriod()
    }

    override fun onDestroy() {
        wallpaperDialog?.dismiss()
        wallpaperDialog = null
        clearPendingPreDrawDismiss()
        super.onDestroy()
        if (::rootView.isInitialized) {
            rootView.removeCallbacks(hideSpeedBadgeRunnable)
        }
        stopHiddenFling()
        stopStripFling()
        cancelPendingScrubFrame()
        recycleVelocityTracker()
        stripVelocityTracker?.recycle()
        stripVelocityTracker = null
        dismissScrubPreview()
        clearFullDecodeQueue(protectCurrent = false)
        midGen.incrementAndGet()
        midCoordinator.cancelAllQueued()
        fitCoordinator.cancelAllQueued()
        viewerExec.shutdownNow()
        currentMidExec.shutdownNow()
        prefetchMidExec.shutdownNow()
        fitExec.shutdownNow()
        decodeKeyToItem.clear()
        fullCache.evictAll()
        midCache.evictAll()
        fitCache.evictAll()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("viewer_pos", currentPos)
    }

    private fun clearPendingPreDrawDismiss() {
        val listener = pendingPreDrawDismiss
        val view = pendingPreDrawView
        pendingPreDrawDismiss = null
        pendingPreDrawView = null
        if (listener != null && view != null && view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }

    private fun clearFullDecodeQueue(protectCurrent: Boolean = true) {
        viewerGen.incrementAndGet()
        val protected = if (protectCurrent) {
            items.getOrNull(currentPos)?.let { setOf(decodeKeyFor(it, "full")) } ?: emptySet()
        } else {
            emptySet()
        }
        fullCoordinator.cancelAllQueued(protectedKeys = protected, onlyQueue = viewerLifoQueue)
    }

    private fun dismissScrubPreview() {
        clearPendingPreDrawDismiss()
        scrubGeneration.incrementAndGet()
        if (::scrubPreview.isInitialized) {
            scrubPreview.tag = null
            scrubPreview.setTag(R.id.scrubPreview, null)
            scrubPreview.setTag(R.id.pager, null)
            scrubPreview.setImageDrawable(null)
            scrubPreview.visibility = View.GONE
        }
        hideScrubCounter()
    }

    private fun applyBitmapWithTier(
        iv: ImageView,
        itemKey: String,
        tier: ViewerQualityTier,
        bmp: Bitmap
    ): Boolean {
        val prevKey = iv.getTag(R.id.scrubPreview) as? String
        val prevTier = (iv.getTag(R.id.pager) as? ViewerQualityTier) ?: ViewerQualityTier.NONE
        if (!ViewerDisplayGuard.shouldApply(prevKey, prevTier, itemKey, tier)) {
            return false
        }
        iv.setTag(R.id.scrubPreview, itemKey)
        iv.setTag(R.id.pager, tier)
        iv.setImageBitmap(bmp)
        return true
    }

    private fun showScrubPreview(pos: Int) {
        val item = items.getOrNull(pos) ?: return
        clearPendingPreDrawDismiss()
        val sGen = scrubGeneration.incrementAndGet()
        scrubPreview.visibility = View.VISIBLE
        val itemKey = keyFor(item)
        val fullKey = decodeKeyFor(item, "full")
        val midKey = decodeKeyFor(item, "mid")
        val fitKey = fitThumbKeyFor(item)
        decodeKeyToItem[fullKey] = item
        decodeKeyToItem[midKey] = item
        decodeKeyToItem[fitKey] = item

        fullCache.get(fullKey)?.let {
            scrubPreview.tag = null
            applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.FULL, it)
            return
        }
        midCache.get(midKey)?.let {
            scrubPreview.tag = null
            applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.MID, it)
            return
        }
        // P1-B: 全体像プレビュー（FIT_THUMB）を一覧正方形より優先する
        val cachedFit = fitCache.get(fitKey)
        if (cachedFit != null) {
            scrubPreview.tag = null
            applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.FIT_THUMB, cachedFit)
        } else {
            val tKey = thumbKeyFor(item)
            scrubPreview.tag = tKey
            val cachedThumb = ThumbEngine.getCached(tKey)
            if (cachedThumb != null) {
                applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.SQUARE, cachedThumb)
            } else {
                val prevKey = scrubPreview.getTag(R.id.scrubPreview) as? String
                if (prevKey != itemKey) {
                    scrubPreview.setTag(R.id.scrubPreview, itemKey)
                    scrubPreview.setTag(R.id.pager, ViewerQualityTier.NONE)
                    scrubPreview.setImageDrawable(null)
                }
            }
            // 非同期で全体像 FIT_THUMB を先に準備する（正方形の代用を長引かせない）
            fitCoordinator.request(fitKey, fitExec, fitQueue) { fitBmp ->
                if (fitBmp == null) return@request
                runOnUiThread {
                    if (scrubGeneration.get() == sGen && isScrubbing() && !isFinishing && !isDestroyed) {
                        scrubPreview.tag = null
                        applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.FIT_THUMB, fitBmp)
                    }
                }
            }
        }
        // P0-2 / H-01: 現在要求を最新1件の専用枠に置き、先読みキューにあれば昇格させる
        currentMidSlot.submit {
            if (scrubGeneration.get() != sGen || isFinishing || isDestroyed) return@submit
            midCoordinator.requestOrPromote(midKey, currentMidExec, currentMidQueue) { bmp ->
                if (bmp == null) return@requestOrPromote
                runOnUiThread {
                    if (scrubGeneration.get() == sGen && isScrubbing() && !isFinishing && !isDestroyed) {
                        scrubPreview.tag = null
                        applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.MID, bmp)
                    }
                }
            }
        }
    }

    private fun dismissPreviewAfterHolderPreDraw(holderImg: View, sGen: Long, expectedKey: String? = null) {
        clearPendingPreDrawDismiss()
        val vto = holderImg.viewTreeObserver
        if (!vto.isAlive) {
            if (scrubGeneration.get() == sGen && !isScrubbing()) dismissScrubPreview()
            return
        }
        val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (holderImg.viewTreeObserver.isAlive) {
                    holderImg.viewTreeObserver.removeOnPreDrawListener(this)
                }
                if (pendingPreDrawDismiss === this) {
                    pendingPreDrawDismiss = null
                    pendingPreDrawView = null
                }
                if (scrubGeneration.get() == sGen && !isScrubbing()) {
                    dismissScrubPreview()
                }
                return true
            }
        }
        pendingPreDrawDismiss = listener
        pendingPreDrawView = holderImg
        vto.addOnPreDrawListener(listener)
        holderImg.invalidate()
        // M-07 / M-R05: 数フレーム分の猶予後に必ず解除してプレビュー残留を防ぐ
        holderImg.postDelayed({
            if (pendingPreDrawDismiss === listener && scrubGeneration.get() == sGen && !isScrubbing()) {
                dismissScrubPreview()
            }
        }, 64L)
    }

    private fun ensureCurrentFull(pos: Int) {
        val item = items.getOrNull(pos) ?: return
        val itemKey = keyFor(item)
        val fullKey = decodeKeyFor(item, "full")
        decodeKeyToItem[fullKey] = item
        val holder = pager.findViewHolderForAdapterPosition(pos) as? ViewerVH
        val cached = fullCache.get(fullKey)
        if (cached != null) {
            if (holder != null && holder.img.tag == itemKey) {
                applyBitmapWithTier(holder.img, itemKey, ViewerQualityTier.FULL, cached)
            }
            return
        }
        val reqGen = viewerGen.get()
        fullCoordinator.request(fullKey, viewerExec, viewerLifoQueue) { bmp ->
            runOnUiThread {
                if (isFinishing || isDestroyed || currentPos != pos) return@runOnUiThread
                val curHolder = pager.findViewHolderForAdapterPosition(pos) as? ViewerVH
                if (bmp != null && curHolder != null && curHolder.img.tag == itemKey) {
                    // ズーム中でも同キーの高画質昇格のみ許可し、ズーム状態は保持する
                    applyBitmapWithTier(curHolder.img, itemKey, ViewerQualityTier.FULL, bmp)
                } else if (bmp != null && reqGen == viewerGen.get()) {
                    adapter.notifyItemChanged(pos)
                }
            }
        }
    }

    private fun finishScrub() {
        // H-02: postOnAnimation で予約された最終 MOVE 位置を破棄せずに同期反映してからキャンセルする
        flushPendingScrubFrame()
        cancelPendingScrubFrame()
        clearFullDecodeQueue(protectCurrent = true)
        val pos = currentPos
        if (scrubInitialPos != RecyclerView.NO_POSITION) {
            if (scrubInitialPos != pos && scrubInitialPos in items.indices) {
                thumbAdapter.notifyItemChanged(scrubInitialPos, PAYLOAD_STATE)
            }
            if (pos in items.indices) {
                thumbAdapter.notifyItemChanged(pos, PAYLOAD_STATE)
            }
            scrubInitialPos = RecyclerView.NO_POSITION
        }
        val sGen = scrubGeneration.incrementAndGet()
        layoutMgr.scrollToPositionWithOffset(pos, 0)
        val item = items.getOrNull(pos)
        if (item != null) {
            val itemKey = keyFor(item)
            val fullKey = decodeKeyFor(item, "full")
            decodeKeyToItem[fullKey] = item
            val cached = fullCache.get(fullKey)
            if (cached != null) {
                applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.FULL, cached)
                val vh = pager.findViewHolderForAdapterPosition(pos) as? ViewerVH
                if (vh != null && vh.img.tag == itemKey) {
                    applyBitmapWithTier(vh.img, itemKey, ViewerQualityTier.FULL, cached)
                    dismissPreviewAfterHolderPreDraw(vh.img, sGen, itemKey)
                } else {
                    adapter.notifyItemChanged(pos)
                    pager.post {
                        if (scrubGeneration.get() != sGen || isScrubbing()) return@post
                        val nextVh = pager.findViewHolderForAdapterPosition(pos) as? ViewerVH
                        if (nextVh != null && nextVh.img.tag == itemKey) {
                            applyBitmapWithTier(nextVh.img, itemKey, ViewerQualityTier.FULL, cached)
                            dismissPreviewAfterHolderPreDraw(nextVh.img, sGen, itemKey)
                        } else {
                            pager.postDelayed({
                                if (scrubGeneration.get() == sGen && !isScrubbing()) {
                                    dismissScrubPreview()
                                }
                            }, 32L)
                        }
                    }
                }
            } else {
                fullCoordinator.request(fullKey, viewerExec, viewerLifoQueue) { bmp ->
                    runOnUiThread {
                        if (scrubGeneration.get() != sGen || isScrubbing() || currentPos != pos ||
                            isFinishing || isDestroyed
                        ) {
                            return@runOnUiThread
                        }
                        if (bmp != null) {
                            applyBitmapWithTier(scrubPreview, itemKey, ViewerQualityTier.FULL, bmp)
                            val vh = pager.findViewHolderForAdapterPosition(pos) as? ViewerVH
                            if (vh != null && vh.img.tag == itemKey) {
                                applyBitmapWithTier(vh.img, itemKey, ViewerQualityTier.FULL, bmp)
                                dismissPreviewAfterHolderPreDraw(vh.img, sGen, itemKey)
                            } else {
                                adapter.notifyItemChanged(pos)
                                pager.post {
                                    if (scrubGeneration.get() != sGen || isScrubbing()) return@post
                                    val nextVh = pager.findViewHolderForAdapterPosition(pos) as? ViewerVH
                                    if (nextVh != null && nextVh.img.tag == itemKey) {
                                        applyBitmapWithTier(nextVh.img, itemKey, ViewerQualityTier.FULL, bmp)
                                        dismissPreviewAfterHolderPreDraw(nextVh.img, sGen, itemKey)
                                    } else {
                                        pager.postDelayed({
                                            if (scrubGeneration.get() == sGen && !isScrubbing()) {
                                                dismissScrubPreview()
                                            }
                                        }, 32L)
                                    }
                                }
                            }
                        } else {
                            dismissScrubPreview()
                        }
                    }
                }
            }
        } else {
            dismissScrubPreview()
        }
        updateOverlayInfo()
        prefetchAround(pos, lastDir, clearQueue = false)
    }

    private fun isCurrentZoomed(): Boolean {
        val vh = pager.findViewHolderForAdapterPosition(currentPos) as? ViewerVH
        return vh?.img?.isZoomed() == true
    }

    private fun scrollThumbToCenter(pos: Int, smooth: Boolean) {
        if (pos !in items.indices) return
        if (smooth) {
            thumbStrip.post { thumbMgr.scrollToPositionWithOffset(pos, 0) }
        } else {
            thumbMgr.scrollToPositionWithOffset(pos, 0)
        }
    }

    private fun jumpTo(pos: Int) {
        if (pos !in items.indices || pos == currentPos) return
        val old = currentPos
        lastDir = if (pos > old) 1 else -1
        currentPos = pos
        dismissScrubPreview()
        clearFullDecodeQueue()
        layoutMgr.scrollToPositionWithOffset(pos, 0)
        updateOverlayInfo()
        prefetchAround(pos, lastDir)
        thumbAdapter.notifyItemChanged(old, PAYLOAD_STATE)
        thumbAdapter.notifyItemChanged(pos, PAYLOAD_STATE)
        scrollThumbToCenter(pos, smooth = true)
    }

    private fun isSelecting(): Boolean = selectedItems.isNotEmpty()

    private fun toggleSelection(pos: Int) {
        val item = items.getOrNull(pos) ?: return
        val key = keyFor(item)
        if (selectedItems.containsKey(key)) {
            selectedItems.remove(key)
        } else {
            selectedItems[key] = item
        }
        thumbAdapter.notifyItemChanged(pos, PAYLOAD_STATE)
        updateSelectionUi()
    }

    private fun clearSelection() {
        if (selectedItems.isEmpty()) return
        selectedItems.clear()
        thumbAdapter.notifyDataSetChanged()
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        backCallback.isEnabled = isSelecting()
        if (isSelecting()) {
            barsVisible = true
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            normalActions.visibility = View.GONE
            selectionActions.visibility = View.VISIBLE
            tvTitle.text = "${selectedItems.size}件選択中"
        } else {
            normalActions.visibility = View.VISIBLE
            selectionActions.visibility = View.GONE
            updateOverlayInfo()
        }
    }

    private fun copyOrMoveSelected(move: Boolean) {
        val snapshot = selectedItems.values.toList()
        if (snapshot.isEmpty()) return
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                snapshot.mapNotNull { it.path?.let(::File) }.filter { it.exists() }
            }
            if (files.isEmpty()) {
                Util.toast(this@ImageViewerActivity, "対象ファイルが見つかりません")
                return@launch
            }
            FileClipboard.set(files, move)
            val label = if (move) "切り取り" else "コピー"
            val skipped = snapshot.size - files.size
            val msg = if (skipped > 0) {
                "${files.size}件を${label}しました（対象外 ${skipped}件）"
            } else {
                "${files.size}件を${label}しました"
            }
            Util.toast(this@ImageViewerActivity, msg)
            clearSelection()
        }
    }

    private fun applyDeletedKeys(deletedKeys: Set<String>) {
        if (deletedKeys.isEmpty()) return
        setResult(RESULT_OK)
        val prevKey = items.getOrNull(currentPos)?.let(::keyFor)
        val prevPos = currentPos
        for (it in items) {
            val k = keyFor(it)
            if (k in deletedKeys) {
                val fk = decodeKeyFor(it, "full")
                val mk = decodeKeyFor(it, "mid")
                val fitK = fitThumbKeyFor(it)
                fullCache.remove(fk)
                midCache.remove(mk)
                fitCache.remove(fitK)
                decodeKeyToItem.remove(fk)
                decodeKeyToItem.remove(mk)
                decodeKeyToItem.remove(fitK)
                selectedItems.remove(k)
            }
        }
        for (k in deletedKeys) {
            selectedItems.remove(k)
        }
        items.removeAll { keyFor(it) in deletedKeys }
        ViewerSession.items.removeAll { keyFor(it) in deletedKeys }
        if (items.isEmpty()) {
            finish()
            return
        }
        scrubPredictor.updateMaxItems(items.size)
        currentPos = if (prevKey != null && prevKey !in deletedKeys) {
            items.indexOfFirst { keyFor(it) == prevKey }.takeIf { it >= 0 }
                ?: prevPos.coerceIn(0, items.lastIndex)
        } else {
            prevPos.coerceIn(0, items.lastIndex)
        }
        dismissScrubPreview()
        adapter.notifyDataSetChanged()
        thumbAdapter.notifyDataSetChanged()
        pager.scrollToPosition(currentPos)
        scrollThumbToCenter(currentPos, smooth = false)
        updateSelectionUi()
        updateOverlayInfo()
        prefetchAround(currentPos, 0)
    }

    private fun deleteItemsWithPermission(targets: List<ViewerItem>) {
        if (isDeleting || targets.isEmpty()) return
        isDeleting = true
        lifecycleScope.launch {
            var needsConsentUris: List<Uri> = emptyList()
            var recoverIntentSender: android.content.IntentSender? = null
            var recoverKeys: Set<String> = emptySet()

            val deletedKeys = withContext(Dispatchers.IO) {
                val removed = HashSet<String>()
                val pendingUris = ArrayList<Uri>()
                val pendingKeys = HashSet<String>()
                for (item in targets) {
                    val k = keyFor(item)
                    try {
                        val ok = if (item.id >= 0) {
                            val u = item.uri ?: Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES)
                            contentResolver.delete(u, null, null) > 0
                        } else {
                            item.path?.let { File(it).delete() } ?: false
                        }
                        if (ok) {
                            removed.add(k)
                        } else if (item.id >= 0) {
                            pendingUris.add(item.uri ?: Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES))
                            pendingKeys.add(k)
                        }
                    } catch (sec: SecurityException) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sec is RecoverableSecurityException) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && item.id >= 0) {
                                pendingUris.add(item.uri ?: Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES))
                                pendingKeys.add(k)
                            } else if (recoverIntentSender == null) {
                                recoverIntentSender = sec.userAction.actionIntent.intentSender
                                recoverKeys = setOf(k)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && pendingUris.isNotEmpty()) {
                    needsConsentUris = pendingUris
                    pendingDeleteKeys = pendingKeys
                }
                removed
            }

            if (deletedKeys.isNotEmpty()) {
                applyDeletedKeys(deletedKeys)
                Util.toast(this@ImageViewerActivity, "${deletedKeys.size}件削除しました")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && needsConsentUris.isNotEmpty()) {
                try {
                    val pi = MediaStore.createDeleteRequest(contentResolver, needsConsentUris)
                    deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                    return@launch
                } catch (_: Throwable) {
                }
            } else if (recoverIntentSender != null) {
                try {
                    pendingDeleteKeys = recoverKeys
                    deleteLauncher.launch(IntentSenderRequest.Builder(recoverIntentSender!!).build())
                    return@launch
                } catch (_: Throwable) {
                }
            }

            isDeleting = false
            if (deletedKeys.isEmpty()) {
                Util.toast(this@ImageViewerActivity, "削除失敗")
            }
        }
    }

    private fun toggleBars() {
        if (isSelecting()) return
        barsVisible = !barsVisible
        val vis = if (barsVisible) View.VISIBLE else View.GONE
        topBar.visibility = vis
        bottomBar.visibility = vis
        if (barsVisible) {
            scrollThumbToCenter(currentPos, smooth = false)
        }
    }

    private fun updateOverlayInfo() {
        if (items.isEmpty()) return
        val item = items[currentPos]
        val expectedKey = keyFor(item)
        val gen = infoGen.incrementAndGet()
        if (!isSelecting()) {
            tvTitle.text = item.name
        }
        updateScrubCounterText()
        tvInfo.text = Util.formatSize(item.size)
        if (isScrubbing()) return
        val path = item.path
        if (path != null) {
            lifecycleScope.launch {
                val info = withContext(Dispatchers.IO) { FmCore.imageInfo(path) }
                val curItem = items.getOrNull(currentPos)
                if (gen == infoGen.get() && curItem != null && keyFor(curItem) == expectedKey &&
                    !isScrubbing() && info.isNotEmpty()
                ) {
                    val p = info.split('\u0001')
                    if (p.size >= 4) {
                        val sz = p[2].toLongOrNull() ?: item.size
                        tvInfo.text = "${p[0]}×${p[1]} ・ ${Util.formatSize(sz)} ・ ${p[3]}"
                    }
                }
            }
        }
    }

    private fun uriFor(item: ViewerItem): Uri? {
        item.uri?.let { return it }
        if (item.id >= 0) return Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES)
        val p = item.path ?: return null
        return try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", File(p))
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveThemeColor(ctx: Context, attr: Int, fallbackRes: Int): Int {
        val tv = android.util.TypedValue()
        return if (ctx.theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) androidx.core.content.ContextCompat.getColor(ctx, tv.resourceId) else tv.data
        } else {
            androidx.core.content.ContextCompat.getColor(ctx, fallbackRes)
        }
    }

    private fun showWallpaperMenu() {
        if (isFinishing || isDestroyed) return
        if (isSettingWallpaper) {
            Util.toast(this, "壁紙を設定中です…")
            return
        }
        val item = items.getOrNull(currentPos) ?: return
        val cropNorm = (pager.findViewHolderForAdapterPosition(currentPos) as? ViewerVH)?.img?.getVisibleNormalizedRect()
        val builder = AlertDialog.Builder(this)
        val dialogCtx = builder.context
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val primaryColor = resolveThemeColor(dialogCtx, android.R.attr.textColorPrimary, R.color.text_main)
        val secondaryColor = resolveThemeColor(dialogCtx, android.R.attr.textColorSecondary, R.color.text_sub)
        val accentColor = 0xFF1976D2.toInt()
        val chipUnselectedBg = 0x22888888
        var selectedMode = Prefs.wallpaperBgMode

        val root = android.widget.LinearLayout(dialogCtx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        val modeLabel = TextView(dialogCtx).apply {
            text = getString(R.string.wallpaper_mode_label)
            textSize = 12f
            setTextColor(secondaryColor)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(modeLabel)

        val chipRow = android.widget.LinearLayout(dialogCtx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val modeLabels = listOf(
            R.string.wallpaper_mode_auto,
            R.string.wallpaper_mode_black,
            R.string.wallpaper_mode_white,
            R.string.wallpaper_mode_crop
        )
        val chipViews = ArrayList<TextView>(modeLabels.size)
        fun refreshChips() {
            for (i in chipViews.indices) {
                val active = i == selectedMode
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (active) accentColor else chipUnselectedBg)
                }
                chipViews[i].background = bg
                chipViews[i].isSelected = active
                chipViews[i].setTextColor(if (active) Color.WHITE else primaryColor)
            }
        }
        for (i in modeLabels.indices) {
            val chip = TextView(dialogCtx).apply {
                text = getString(modeLabels[i])
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    selectedMode = i
                    refreshChips()
                }
            }
            chipViews.add(chip)
            chipRow.addView(chip)
        }
        refreshChips()
        root.addView(chipRow)

        fun makeDivider(topDp: Int, bottomDp: Int): View = View(dialogCtx).apply {
            setBackgroundColor(0x33888888)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                topMargin = dp(topDp)
                bottomMargin = dp(bottomDp)
            }
        }
        root.addView(makeDivider(14, 4))

        val options = listOf(
            R.string.wallpaper_home to {
                Prefs.wallpaperBgMode = selectedMode
                applyWallpaperDirect(item, WallpaperManager.FLAG_SYSTEM, cropNorm, selectedMode)
            },
            R.string.wallpaper_lock to {
                Prefs.wallpaperBgMode = selectedMode
                applyWallpaperDirect(item, WallpaperManager.FLAG_LOCK, cropNorm, selectedMode)
            },
            R.string.wallpaper_both to {
                Prefs.wallpaperBgMode = selectedMode
                applyWallpaperDirect(item, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK, cropNorm, selectedMode)
            },
            R.string.wallpaper_system to { openSystemWallpaperChooser(item) }
        )

        var dlg: AlertDialog? = null
        val selectableAttr = android.util.TypedValue()
        dialogCtx.theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableAttr, true)
        for ((idx, pair) in options.withIndex()) {
            val (resId, action) = pair
            if (idx == 3) {
                root.addView(makeDivider(4, 4))
            }
            val row = TextView(dialogCtx).apply {
                text = getString(resId)
                textSize = 16f
                setTextColor(primaryColor)
                gravity = android.view.Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                setPadding(dp(4), dp(10), dp(4), dp(10))
                if (selectableAttr.resourceId != 0) {
                    setBackgroundResource(selectableAttr.resourceId)
                }
                setOnClickListener {
                    dlg?.dismiss()
                    action()
                }
            }
            root.addView(row)
        }

        wallpaperDialog?.dismiss()
        dlg = builder
            .setTitle(R.string.wallpaper_title)
            .setView(root)
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                if (wallpaperDialog === dlg) {
                    wallpaperDialog = null
                }
            }
            .create()
        wallpaperDialog = dlg
        dlg.show()
    }

    private fun detectAutoBgColor(bmp: Bitmap, rect: Rect): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bmp.config == Bitmap.Config.HARDWARE) {
            return Color.BLACK
        }
        val sw = bmp.width
        val sh = bmp.height
        if (sw <= 0 || sh <= 0) return Color.BLACK
        val l = rect.left.coerceIn(0, sw - 1)
        val t = rect.top.coerceIn(0, sh - 1)
        val r = (rect.right - 1).coerceIn(l, sw - 1)
        val b = (rect.bottom - 1).coerceIn(t, sh - 1)
        val w = r - l
        val h = b - t
        val xs = intArrayOf(l, l + w / 4, l + w / 2, l + (w * 3) / 4)
        val ys = intArrayOf(t, t + h / 4, t + h / 2, t + (h * 3) / 4)

        var lumSum = 0.0
        var count = 0
        for (i in 0..3) {
            val sx = xs[i]
            val sy = ys[i]
            val samples = when (i) {
                0 -> intArrayOf(bmp.getPixel(l, t), bmp.getPixel(r, t), bmp.getPixel(l, b), bmp.getPixel(r, b))
                else -> intArrayOf(bmp.getPixel(sx, t), bmp.getPixel(sx, b), bmp.getPixel(l, sy), bmp.getPixel(r, sy))
            }
            for (c in samples) {
                if (Color.alpha(c) < 128) continue
                val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                lumSum += lum
                count++
            }
        }
        return if (count > 0 && (lumSum / count) >= 180.0) Color.WHITE else Color.BLACK
    }

    private fun centerCropRect(base: Rect, targetAspect: Float, maxW: Int, maxH: Int): Rect {
        val bw = base.width().coerceAtLeast(1)
        val bh = base.height().coerceAtLeast(1)
        val baseAspect = bw.toFloat() / bh.toFloat()
        return if (baseAspect > targetAspect) {
            val cropW = (bh * targetAspect).toInt().coerceIn(1, bw)
            val x = (base.left + (bw - cropW) / 2).coerceIn(0, maxW - cropW)
            Rect(x, base.top.coerceIn(0, maxH - 1), (x + cropW).coerceIn(1, maxW), base.bottom.coerceIn(1, maxH))
        } else {
            val cropH = (bw / targetAspect).toInt().coerceIn(1, bh)
            val y = (base.top + (bh - cropH) / 2).coerceIn(0, maxH - cropH)
            Rect(base.left.coerceIn(0, maxW - 1), y, base.right.coerceIn(1, maxW), (y + cropH).coerceIn(1, maxH))
        }
    }

    private fun applyWallpaperDirect(item: ViewerItem, flags: Int, cropNorm: RectF?, bgMode: Int) {
        if (isSettingWallpaper) return
        isSettingWallpaper = true
        val rawBounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
        val portW = minOf(rawBounds.first, rawBounds.second).coerceAtLeast(1)
        val portH = maxOf(rawBounds.first, rawBounds.second).coerceAtLeast(1)
        val maxSide = portH
        val scale = if (maxSide > 3200) 3200f / maxSide else 1f
        val screenW = (portW * scale).toInt().coerceAtLeast(1)
        val screenH = (portH * scale).toInt().coerceAtLeast(1)
        val decodeMaxDim = maxOf(screenW, screenH).coerceAtLeast(maxDim)
        val appCtx = applicationContext
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val wm = WallpaperManager.getInstance(appCtx)
                if (!wm.isWallpaperSupported || !wm.isSetWallpaperAllowed) {
                    return@withContext false
                }
                var src: Bitmap? = decodeItem(appCtx, item, decodeMaxDim) ?: return@withContext false
                var outBmp: Bitmap? = null
                try {
                    val s = src ?: return@withContext false
                    val sw = s.width
                    val sh = s.height
                    if (sw <= 0 || sh <= 0) return@withContext false
                    val baseRect = if (cropNorm != null) {
                        val l = (cropNorm.left * sw).toInt().coerceIn(0, sw - 1)
                        val t = (cropNorm.top * sh).toInt().coerceIn(0, sh - 1)
                        val r = (cropNorm.right * sw).toInt().coerceIn(l + 1, sw)
                        val b = (cropNorm.bottom * sh).toInt().coerceIn(t + 1, sh)
                        Rect(l, t, r, b)
                    } else {
                        Rect(0, 0, sw, sh)
                    }
                    val target = Bitmap.createBitmap(screenW, screenH, Bitmap.Config.ARGB_8888)
                    outBmp = target
                    val canvas = Canvas(target)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    if (bgMode == 3) {
                        val targetAspect = screenW.toFloat() / screenH.toFloat()
                        val srcRect = centerCropRect(baseRect, targetAspect, sw, sh)
                        canvas.drawColor(Color.BLACK)
                        canvas.drawBitmap(s, srcRect, Rect(0, 0, screenW, screenH), paint)
                    } else {
                        val bgColor = when (bgMode) {
                            1 -> Color.BLACK
                            2 -> Color.WHITE
                            else -> detectAutoBgColor(s, baseRect)
                        }
                        canvas.drawColor(bgColor)
                        val bw = baseRect.width().coerceAtLeast(1)
                        val bh = baseRect.height().coerceAtLeast(1)
                        val fitScale = minOf(screenW.toFloat() / bw.toFloat(), screenH.toFloat() / bh.toFloat())
                        val dstW = kotlin.math.round(bw * fitScale).toInt().coerceIn(1, screenW)
                        val dstH = kotlin.math.round(bh * fitScale).toInt().coerceIn(1, screenH)
                        val dstL = (screenW - dstW) / 2
                        val dstT = (screenH - dstH) / 2
                        canvas.drawBitmap(s, baseRect, Rect(dstL, dstT, dstL + dstW, dstT + dstH), paint)
                    }
                    s.recycle()
                    src = null
                    wm.setBitmap(target, null, true, flags) != 0
                } catch (t: Throwable) {
                    Log.w("ImageViewer", "applyWallpaperDirect failed", t)
                    false
                } finally {
                    outBmp?.recycle()
                    src?.recycle()
                }
            }
            isSettingWallpaper = false
            if (!isFinishing && !isDestroyed) {
                Util.toast(
                    this@ImageViewerActivity,
                    getString(if (ok) R.string.wallpaper_set_success else R.string.wallpaper_set_failed)
                )
            }
        }
    }

    private fun openSystemWallpaperChooser(item: ViewerItem) {
        val uri = uriFor(item) ?: run {
            Util.toast(this, getString(R.string.wallpaper_set_failed))
            return
        }
        try {
            val intent = WallpaperManager.getInstance(this).getCropAndSetWallpaperIntent(uri).apply {
                clipData = ClipData.newRawUri(null, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
            return
        } catch (t: Throwable) {
            Log.w("ImageViewer", "getCropAndSetWallpaperIntent failed", t)
        }
        try {
            val rawMime = item.mime ?: Util.mimeFor(File(item.name))
            val mime = if (rawMime.startsWith("image/")) rawMime else "image/*"
            val fallback = Intent(Intent.ACTION_ATTACH_DATA).apply {
                setDataAndType(uri, mime)
                putExtra("mimeType", mime)
                clipData = ClipData.newRawUri(null, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(fallback, getString(R.string.wallpaper_title)).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(chooser)
        } catch (t: Throwable) {
            Log.w("ImageViewer", "ACTION_ATTACH_DATA fallback failed", t)
            Util.toast(this, getString(R.string.wallpaper_set_failed))
        }
    }

    private fun shareCurrent() {
        val item = items.getOrNull(currentPos) ?: return
        val uri = uriFor(item) ?: return
        try {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = item.mime ?: Util.mimeFor(File(item.name))
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, null))
        } catch (_: Throwable) {
            Util.toast(this, "共有できません")
        }
    }

    private fun openExternalCurrent() {
        val item = items.getOrNull(currentPos) ?: return
        val uri = uriFor(item) ?: return
        val mime = item.mime ?: Util.mimeFor(File(item.name))
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(i)
        } catch (_: Throwable) {
            Util.toast(this, "対応アプリがありません")
        }
    }

    private fun deleteCurrent() {
        val item = items.getOrNull(currentPos) ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_delete)
            .setMessage("${item.name} を削除しますか？")
            .setPositiveButton(R.string.ok) { _, _ ->
                deleteItemsWithPermission(listOf(item))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteSelected() {
        if (selectedItems.isEmpty()) return
        val targets = selectedItems.values.toList()
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_delete)
            .setMessage("${targets.size}件の画像を削除しますか？")
            .setPositiveButton(R.string.ok) { _, _ ->
                deleteItemsWithPermission(targets)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun keyFor(item: ViewerItem): String = "${item.id}:${item.path ?: item.uri ?: item.name}"

    private fun decodeKeyFor(item: ViewerItem, tierTag: String): String =
        "$tierTag:${item.id}:${item.mtime}:${item.size}:${item.path ?: item.uri ?: item.name}"

    private fun fitThumbKeyFor(item: ViewerItem): String =
        "fit1:exif:${item.id}:${item.mtime}:${item.size}:$FIT_THUMB_DIM:${item.path ?: item.uri ?: item.name}"

    private fun prefetchPredictedFitThumbs(predicted: List<Int>) {
        if (predicted.isEmpty()) return
        val newKeys = HashSet<String>(predicted.size)
        for (idx in predicted) {
            val it = items.getOrNull(idx) ?: continue
            val fk = fitThumbKeyFor(it)
            newKeys.add(fk)
            decodeKeyToItem[fk] = it
            if (fitCache.get(fk) == null && midCache.get(decodeKeyFor(it, "mid")) == null &&
                fullCache.get(decodeKeyFor(it, "full")) == null
            ) {
                fitCoordinator.request(fk, fitExec, fitQueue, subscriber = null)
            }
        }
        // 窓の差分だけ未着手の古い予測をキャンセル（現在位置は保護）
        val curFitKey = items.getOrNull(currentPos)?.let(::fitThumbKeyFor)
        val protected = if (curFitKey != null) setOf(curFitKey) else emptySet()
        for (oldKey in lastPredictedFitKeys) {
            if (oldKey !in newKeys) {
                fitCoordinator.cancelIfNotStarted(oldKey, protected)
            }
        }
        lastPredictedFitKeys = newKeys
    }

    private fun prefetchMidPredicted(predicted: List<Int>, curPos: Int, dir: Int, highSpeed: Boolean) {
        midGen.incrementAndGet()
        if (highSpeed) {
            // 高速時は予測先・減速先のみ少数に絞り、それ以外の未着手先読みをキャンセル・除去する
            val targets = predicted.take(6).filter { it != curPos }
            val keepKeys = HashSet<String>(targets.size + 1)
            items.getOrNull(curPos)?.let { keepKeys.add(decodeKeyFor(it, "mid")) }
            for (idx in targets) {
                items.getOrNull(idx)?.let { keepKeys.add(decodeKeyFor(it, "mid")) }
            }
            midCoordinator.cancelAllQueued(protectedKeys = keepKeys, onlyQueue = prefetchMidQueue)
            for (idx in targets.asReversed()) {
                val it = items.getOrNull(idx) ?: continue
                val midKey = decodeKeyFor(it, "mid")
                val fullKey = decodeKeyFor(it, "full")
                decodeKeyToItem[midKey] = it
                if (midCache.get(midKey) == null && fullCache.get(fullKey) == null) {
                    midCoordinator.request(midKey, prefetchMidExec, prefetchMidQueue, subscriber = null)
                }
            }
        } else {
            prefetchMid(curPos, dir, 12, 4)
        }
    }

    private fun downscaleToMaxLong(src: Bitmap, maxLong: Int): Bitmap {
        val oLong = maxOf(src.width, src.height)
        return if (oLong > (maxLong * 3) / 2) {
            val s = maxLong.toFloat() / oLong.toFloat()
            val tw = (src.width * s).toInt().coerceAtLeast(1)
            val th = (src.height * s).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(src, tw, th, true).also {
                if (it !== src) src.recycle()
            }
        } else {
            src
        }
    }

    private fun decodeFitThumb(ctx: Context, item: ViewerItem, maxLong: Int): Bitmap? {
        val path = item.path
        if (path != null) {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    val longest = maxOf(bounds.outWidth, bounds.outHeight)
                    var sample = 1
                    while (longest / (sample * 2) >= maxLong) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    BitmapFactory.decodeFile(path, opts)?.let { raw ->
                        val oriented = ThumbEngine.applyExifIfNeeded(path, raw)
                        return downscaleToMaxLong(oriented, maxLong)
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val uri = uriFor(item) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / (sample * 2) >= maxLong) {
                    sample *= 2
                }
            }
            val raw = ctx.contentResolver.openInputStream(uri)?.use {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null
            // M-08: URI 経路でも EXIF 回転・反転と縮小上限を適用
            val oriented = ThumbEngine.applyExifFromUri(ctx, uri, raw)
            downscaleToMaxLong(oriented, maxLong)
        } catch (_: Throwable) {
            null
        }
    }

    private fun thumbKeyFor(item: ViewerItem): String {
        item.cachedThumbKey?.let { return it }
        return "v3:${MediaBrowserActivity.M_IMAGES}:${item.id}:${item.mtime}:${item.size}:${item.path ?: item.name}".also {
            item.cachedThumbKey = it
        }
    }

    private fun prefetchAround(pos: Int, dir: Int, clearQueue: Boolean = true) {
        val d = if (dir == 0) 1 else dir
        // LIFO queue: enqueue farthest first so nearest (+d, -d) is executed first
        val fullIndices = listOf(pos + 3 * d, pos - 2 * d, pos + 2 * d, pos - d, pos + d)
        if (clearQueue) clearFullDecodeQueue(protectCurrent = true)
        for (idx in fullIndices) {
            if (idx in items.indices) {
                val it = items[idx]
                val fullKey = decodeKeyFor(it, "full")
                decodeKeyToItem[fullKey] = it
                if (fullCache.get(fullKey) == null) {
                    fullCoordinator.request(fullKey, viewerExec, viewerLifoQueue, subscriber = null)
                }
            }
        }
        if (dir == 0) {
            prefetchMid(pos, 1, 16, 16)
            prefetchThumbnails(pos, 1, 50, 50)
        } else {
            prefetchMid(pos, dir, 24, 8)
            prefetchThumbnails(pos, dir, 60, 15)
        }
    }

    private fun prefetchMid(pos: Int, dir: Int, ahead: Int, behind: Int) {
        val d = if (dir == 0) 1 else dir
        midGen.incrementAndGet()
        val curMidKey = items.getOrNull(pos)?.let { decodeKeyFor(it, "mid") }
        val protected = if (curMidKey != null) setOf(curMidKey) else emptySet()
        // H-01: 生の prefetchMidQueue.clear() を廃止し、inFlight と実キューを一体キャンセル
        midCoordinator.cancelAllQueued(protectedKeys = protected, onlyQueue = prefetchMidQueue)
        val maxStep = maxOf(ahead, behind)
        // Enqueue farthest steps first for LIFO so closest items execute first
        for (step in maxStep downTo 1) {
            if (step <= behind) {
                val bIdx = pos - step * d
                if (bIdx in items.indices) {
                    val it = items[bIdx]
                    val midKey = decodeKeyFor(it, "mid")
                    val fullKey = decodeKeyFor(it, "full")
                    decodeKeyToItem[midKey] = it
                    if (midCache.get(midKey) == null && fullCache.get(fullKey) == null) {
                        midCoordinator.request(midKey, prefetchMidExec, prefetchMidQueue, subscriber = null)
                    }
                }
            }
            if (step <= ahead) {
                val fIdx = pos + step * d
                if (fIdx in items.indices) {
                    val it = items[fIdx]
                    val midKey = decodeKeyFor(it, "mid")
                    val fullKey = decodeKeyFor(it, "full")
                    decodeKeyToItem[midKey] = it
                    if (midCache.get(midKey) == null && fullCache.get(fullKey) == null) {
                        midCoordinator.request(midKey, prefetchMidExec, prefetchMidQueue, subscriber = null)
                    }
                }
            }
        }
    }

    private fun decodeMid(ctx: Context, item: ViewerItem): Bitmap? {
        val maxLong = 1024
        val path = item.path
        if (path != null) {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    val longest = maxOf(bounds.outWidth, bounds.outHeight)
                    var sample = 1
                    while (longest / sample > maxLong) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    BitmapFactory.decodeFile(path, opts)?.let { raw ->
                        val oriented = ThumbEngine.applyExifIfNeeded(path, raw)
                        val oLong = maxOf(oriented.width, oriented.height)
                        return if (oLong > (maxLong * 3) / 2) {
                            val s = maxLong.toFloat() / oLong.toFloat()
                            val tw = (oriented.width * s).toInt().coerceAtLeast(1)
                            val th = (oriented.height * s).toInt().coerceAtLeast(1)
                            Bitmap.createScaledBitmap(oriented, tw, th, true).also {
                                if (it !== oriented) oriented.recycle()
                            }
                        } else oriented
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val uri = uriFor(item) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > maxLong) {
                    sample *= 2
                }
            }
            ctx.contentResolver.openInputStream(uri)?.use {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun prefetchThumbnails(pos: Int, dir: Int, ahead: Int, behind: Int) {
        val d = if (dir == 0) 1 else dir
        val list = ArrayList<ThumbPrefetchItem>(ahead + behind)
        val maxStep = maxOf(ahead, behind)
        for (step in 1..maxStep) {
            if (step <= ahead) {
                val fIdx = pos + step * d
                if (fIdx in items.indices) {
                    val it = items[fIdx]
                    val u = if (it.id >= 0) Media.uriFor(it.id, MediaBrowserActivity.M_IMAGES) else it.uri
                    list.add(ThumbPrefetchItem(thumbKeyFor(it), MediaBrowserActivity.M_IMAGES, u, it.path))
                }
            }
            if (step <= behind) {
                val bIdx = pos - step * d
                if (bIdx in items.indices) {
                    val it = items[bIdx]
                    val u = if (it.id >= 0) Media.uriFor(it.id, MediaBrowserActivity.M_IMAGES) else it.uri
                    list.add(ThumbPrefetchItem(thumbKeyFor(it), MediaBrowserActivity.M_IMAGES, u, it.path))
                }
            }
        }
        ThumbEngine.prefetch(this, list, replaceQueue = true)
    }

    private fun decodeItem(ctx: Context, item: ViewerItem, targetMaxDim: Int = maxDim): Bitmap? {
        val path = item.path
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val src = if (path != null && File(path).canRead()) {
                    ImageDecoder.createSource(File(path))
                } else {
                    uriFor(item)?.let { ImageDecoder.createSource(ctx.contentResolver, it) }
                }
                if (src != null) {
                    return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        if (w > targetMaxDim || h > targetMaxDim) {
                            val scale = minOf(targetMaxDim.toFloat() / w, targetMaxDim.toFloat() / h)
                            decoder.setTargetSize(
                                (w * scale).toInt().coerceAtLeast(1),
                                (h * scale).toInt().coerceAtLeast(1)
                            )
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (path != null && File(path).canRead()) {
            val raw = FmCore.decodeImage(path, targetMaxDim)
            if (raw != null && raw.size > 8) {
                val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val w = bb.int
                val h = bb.int
                if (w > 0 && h > 0 && raw.size >= 8 + w * h * 4) {
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw, 8, w * h * 4))
                    return bmp
                }
            }
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, opts)
                var sample = 1
                while (opts.outWidth / sample > targetMaxDim || opts.outHeight / sample > targetMaxDim) {
                    sample *= 2
                }
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.let {
                    return ThumbEngine.applyExifIfNeeded(path, it)
                }
            } catch (_: Throwable) {
            }
        }
        val uri = uriFor(item) ?: return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / sample > targetMaxDim || opts.outHeight / sample > targetMaxDim) {
                sample *= 2
            }
            ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } catch (_: Throwable) {
            null
        }
    }

    private inner class ViewerAdapter : RecyclerView.Adapter<ViewerVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewerVH {
            val ziv = ZoomImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                onSingleTap = { toggleBars() }
                onDoubleTapOverride = {
                    if (!isZoomed() && !isSelecting() && scrubSpeed != 1) {
                        resetScrubSpeedToOne()
                        true
                    } else {
                        false
                    }
                }
            }
            return ViewerVH(ziv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewerVH, position: Int) {
            val item = items[position]
            val itemKey = keyFor(item)
            val fullKey = decodeKeyFor(item, "full")
            val midKey = decodeKeyFor(item, "mid")
            decodeKeyToItem[fullKey] = item
            decodeKeyToItem[midKey] = item

            val prevTag = holder.img.tag as? String
            holder.img.tag = itemKey
            if (prevTag != itemKey) {
                holder.img.resetZoom()
                holder.img.setTag(R.id.scrubPreview, itemKey)
                holder.img.setTag(R.id.pager, ViewerQualityTier.NONE)
            }
            val cached = fullCache.get(fullKey)
            if (cached != null) {
                applyBitmapWithTier(holder.img, itemKey, ViewerQualityTier.FULL, cached)
                return
            }
            val midBmp = midCache.get(midKey)
            if (midBmp != null) {
                applyBitmapWithTier(holder.img, itemKey, ViewerQualityTier.MID, midBmp)
            } else {
                val fitBmp = fitCache.get(fitThumbKeyFor(item))
                if (fitBmp != null) {
                    applyBitmapWithTier(holder.img, itemKey, ViewerQualityTier.FIT_THUMB, fitBmp)
                } else {
                    val thumbBmp = ThumbEngine.getCached(thumbKeyFor(item))
                    if (thumbBmp != null) {
                        applyBitmapWithTier(holder.img, itemKey, ViewerQualityTier.SQUARE, thumbBmp)
                    } else if (prevTag != itemKey) {
                        holder.img.setImageDrawable(null)
                    }
                }
            }
            if (isScrubbing()) return

            val bindGen = viewerGen.get()
            fullCoordinator.request(fullKey, viewerExec, viewerLifoQueue) { bmp ->
                if (bmp == null) return@request
                holder.img.post {
                    if (isFinishing || isDestroyed) return@post
                    // P0-3: bind世代ではなくキーと画質ランクで判定し、旧処理完了でも最新表示へ反映できるようにする
                    if (holder.img.tag == itemKey && (bindGen == viewerGen.get() || currentPos == holder.bindingAdapterPosition)) {
                        applyBitmapWithTier(holder.img, itemKey, ViewerQualityTier.FULL, bmp)
                    }
                }
            }
        }
    }

    private class ViewerVH(val img: ZoomImageView) : RecyclerView.ViewHolder(img)

    private inner class ThumbStripAdapter : RecyclerView.Adapter<ThumbVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbVH {
            val v = layoutInflater.inflate(R.layout.item_viewer_thumb, parent, false)
            return ThumbVH(v).apply {
                itemView.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    if (isSelecting()) toggleSelection(pos) else jumpTo(pos)
                }
                itemView.setOnLongClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                    itemView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    toggleSelection(pos)
                    true
                }
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ThumbVH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) {
                val item = items[position]
                val isSel = selectedItems.containsKey(keyFor(item))
                holder.border.visibility = if (position == currentPos && !isSel) View.VISIBLE else View.GONE
                holder.selOverlay.visibility = if (isSel) View.VISIBLE else View.GONE
                holder.selCheck.visibility = if (isSel) View.VISIBLE else View.GONE
                holder.itemView.isSelected = isSel
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: ThumbVH, position: Int) {
            val item = items[position]
            val key = thumbKeyFor(item)
            val isSel = selectedItems.containsKey(keyFor(item))
            holder.thumb.tag = key
            holder.border.visibility = if (position == currentPos && !isSel) View.VISIBLE else View.GONE
            holder.selOverlay.visibility = if (isSel) View.VISIBLE else View.GONE
            holder.selCheck.visibility = if (isSel) View.VISIBLE else View.GONE
            holder.itemView.isSelected = isSel
            holder.itemView.contentDescription = item.name
            // RAM参照を優先し、ミス時のみバックグラウンド読込（UIスレッドの同期mmap/ハッシュを抑制）
            val ramBmp = ThumbEngine.getCached(key)
            if (ramBmp != null) {
                holder.thumb.setImageBitmap(ramBmp)
                return
            }
            val uri = if (item.id >= 0) Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES) else item.uri
            ThumbEngine.load(this@ImageViewerActivity, key, MediaBrowserActivity.M_IMAGES, holder.thumb, uri, item.path, 64)
        }
    }

    private class ThumbVH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val border: View = v.findViewById(R.id.border)
        val selOverlay: View = v.findViewById(R.id.selOverlay)
        val selCheck: ImageView = v.findViewById(R.id.selCheck)
    }
}
