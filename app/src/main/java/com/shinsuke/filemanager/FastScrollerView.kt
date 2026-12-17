package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.ceil
import kotlin.math.roundToInt

interface FastScrollTarget {
    fun canFastScroll(): Boolean
    fun fastScrollItemCount(): Int
    fun fastScrollSpanCount(): Int
    fun fastScrollFraction(): Float
    fun fastScrollToPosition(pos: Int)
    fun stopFastScroll()
}

class FastScrollerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val handleW = 40f * density
    private val handleH = 54f * density
    private val edgeTouchW = 40f * density
    private val trackPad = 12f * density
    private val bubbleGap = 12f * density
    private val shadowPad = 8f * density

    var onDragStateChanged: ((Boolean) -> Unit)? = null
    var onDragIdle: (() -> Unit)? = null

    private var target: FastScrollTarget? = null
    private var attachedRv: RecyclerView? = null
    private var attachedRvListener: RecyclerView.OnScrollListener? = null
    private var labelProvider: ((Int) -> String)? = null

    private var thumbFraction = 0f
    private var dragging = false
    private var active = false
    private var currentLabel = ""
    private var lastTargetRow = -1
    private var pendingScrollPos = -1
    private var scrollFramePosted = false

    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD212121.toInt()
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val textMetrics = Paint.FontMetrics().also { textPaint.getFontMetrics(it) }
    private val textLineH = textPaint.fontSpacing
    private val rect = RectF()
    private val handleBmp: Bitmap by lazy { buildHandleBitmap() }

    private var cachedLabelText = ""
    private var cachedMaxBubbleW = -1f
    private var cachedBubbleW = 0f
    private var cachedBubbleH = 0f
    private var cachedEllipsizedLines: List<CharSequence> = emptyList()

    private val hideRunnable = Runnable {
        if (!dragging) {
            animate().alpha(0f).setDuration(220).withEndAction {
                active = false
            }.start()
        }
    }

    private val dragIdleRunnable = Runnable {
        if (dragging) {
            onDragIdle?.invoke()
        }
    }

    private val scrollApplyRunnable = Runnable {
        scrollFramePosted = false
        val pos = pendingScrollPos
        if (pos >= 0 && dragging) {
            target?.fastScrollToPosition(pos)
        }
    }

    init {
        alpha = 0f
    }

    private fun buildHandleBitmap(): Bitmap {
        val bw = ceil((handleW + shadowPad * 2f).toDouble()).toInt().coerceAtLeast(1)
        val bh = ceil((handleH + shadowPad * 2f).toDouble()).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setShadowLayer(4f * density, 0f, 1.5f * density, 0x44000000)
        }
        val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF424242.toInt()
            style = Paint.Style.FILL
        }

        val left = shadowPad
        val top = shadowPad
        val r = handleH / 2f
        val pill = RectF(left, top, left + handleW + r, top + handleH)
        c.drawRoundRect(pill, r, r, handlePaint)

        val cy = top + handleH / 2f
        val cx = left + handleW * 0.48f
        val aw = 4.5f * density
        val ah = 4f * density
        val arrowPath = Path()

        val upCy = cy - 8f * density
        arrowPath.moveTo(cx, upCy - ah)
        arrowPath.lineTo(cx - aw, upCy + ah * 0.6f)
        arrowPath.lineTo(cx + aw, upCy + ah * 0.6f)
        arrowPath.close()
        c.drawPath(arrowPath, arrowPaint)

        val dnCy = cy + 8f * density
        arrowPath.reset()
        arrowPath.moveTo(cx, dnCy + ah)
        arrowPath.lineTo(cx - aw, dnCy - ah * 0.6f)
        arrowPath.lineTo(cx + aw, dnCy - ah * 0.6f)
        arrowPath.close()
        c.drawPath(arrowPath, arrowPaint)

        return bmp
    }

    fun attach(rv: RecyclerView, provider: (Int) -> String) {
        val rvTarget = object : FastScrollTarget {
            override fun canFastScroll(): Boolean {
                val count = rv.adapter?.itemCount ?: 0
                if (count <= 0) return false
                return rv.computeVerticalScrollRange() > rv.computeVerticalScrollExtent() + (24f * density)
            }

            override fun fastScrollItemCount(): Int = rv.adapter?.itemCount ?: 0

            override fun fastScrollSpanCount(): Int =
                (rv.layoutManager as? GridLayoutManager)?.spanCount ?: 1

            override fun fastScrollFraction(): Float {
                val range = rv.computeVerticalScrollRange()
                val extent = rv.computeVerticalScrollExtent()
                val offset = rv.computeVerticalScrollOffset()
                val denom = (range - extent).coerceAtLeast(1)
                return (offset.toFloat() / denom).coerceIn(0f, 1f)
            }

            override fun fastScrollToPosition(pos: Int) {
                val lm = rv.layoutManager as? LinearLayoutManager
                if (lm != null) {
                    lm.scrollToPositionWithOffset(pos, 0)
                } else {
                    rv.scrollToPosition(pos)
                }
            }

            override fun stopFastScroll() {
                rv.stopScroll()
            }
        }
        attach(rvTarget, provider)
        attachedRvListener?.let { old -> attachedRv?.removeOnScrollListener(old) }
        val listener = object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (target === rvTarget) {
                    onExternalScrollChanged()
                }
            }
        }
        attachedRv = rv
        attachedRvListener = listener
        rv.addOnScrollListener(listener)
    }

    fun attach(fastTarget: FastScrollTarget, provider: (Int) -> String) {
        target = fastTarget
        labelProvider = provider
        if (!fastTarget.canFastScroll()) {
            hideImmediately()
        }
    }

    fun onExternalScrollChanged() {
        if (dragging) return
        val t = target ?: return
        if (!t.canFastScroll()) {
            hideImmediately()
            return
        }
        thumbFraction = t.fastScrollFraction().coerceIn(0f, 1f)
        showTemporarily()
        invalidate()
    }

    private fun hideImmediately() {
        removeCallbacks(hideRunnable)
        animate().cancel()
        alpha = 0f
        active = false
    }

    private fun showTemporarily() {
        removeCallbacks(hideRunnable)
        animate().cancel()
        if (!active || alpha < 1f) {
            active = true
            animate().alpha(1f).setDuration(120).withEndAction(null).start()
        }
        if (!dragging) {
            postDelayed(hideRunnable, 1800)
        }
    }

    private fun thumbCenterY(): Float {
        val usable = (height - handleH - trackPad * 2f).coerceAtLeast(1f)
        return trackPad + handleH / 2f + thumbFraction * usable
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!active && alpha <= 0f) return
        val t = target ?: return
        if (!t.canFastScroll()) return

        val cy = thumbCenterY()
        val left = width - handleW
        val top = cy - handleH / 2f

        canvas.drawBitmap(handleBmp, left - shadowPad, top - shadowPad, null)

        // Bubble label while dragging
        if (dragging && currentLabel.isNotEmpty()) {
            val padX = 14f * density
            val padY = 9f * density
            val maxBubbleW = (left - bubbleGap - 8f * density).coerceAtLeast(48f * density)
            if (currentLabel != cachedLabelText || maxBubbleW != cachedMaxBubbleW) {
                cachedLabelText = currentLabel
                cachedMaxBubbleW = maxBubbleW
                val lines = currentLabel.split('\n')
                val maxTextW = (maxBubbleW - padX * 2f).coerceAtLeast(24f * density)
                var maxW = 0f
                val ellipsized = ArrayList<CharSequence>(lines.size)
                for (l in lines) {
                    val el = TextUtils.ellipsize(l, textPaint, maxTextW, TextUtils.TruncateAt.END)
                    ellipsized.add(el)
                    val w = textPaint.measureText(el, 0, el.length)
                    if (w > maxW) maxW = w
                }
                cachedEllipsizedLines = ellipsized
                cachedBubbleW = (maxW + padX * 2f).coerceAtMost(maxBubbleW)
                cachedBubbleH = textLineH * ellipsized.size + padY * 2f
            }
            val bw = cachedBubbleW
            val bh = cachedBubbleH
            val bRight = left - bubbleGap
            val bLeft = (bRight - bw).coerceAtLeast(8f * density)
            val bTop = (cy - bh / 2f).coerceIn(8f * density, (height - bh - 8f * density).coerceAtLeast(8f * density))
            rect.set(bLeft, bTop, bLeft + bw, bTop + bh)
            val br = 12f * density
            canvas.drawRoundRect(rect, br, br, bubblePaint)

            var ty = bTop + padY - textMetrics.ascent
            val textCx = bLeft + bw / 2f
            val ellipsized = cachedEllipsizedLines
            for (i in ellipsized.indices) {
                val el = ellipsized[i]
                canvas.drawText(el, 0, el.length, textCx, ty, textPaint)
                ty += textLineH
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val t = target ?: return false
        val x = event.x
        val y = event.y
        if (dragging && (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val pending = pendingScrollPos
                if (pending >= 0 && scrollFramePosted) {
                    t.fastScrollToPosition(pending)
                }
            }
            t.stopFastScroll()
            dragging = false
            lastTargetRow = -1
            pendingScrollPos = -1
            removeCallbacks(scrollApplyRunnable)
            scrollFramePosted = false
            removeCallbacks(dragIdleRunnable)
            onDragStateChanged?.invoke(false)
            postDelayed(hideRunnable, 1800)
            invalidate()
            return true
        }
        if (!t.canFastScroll()) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val inEdge = x >= width - edgeTouchW
                val cy = thumbCenterY()
                val inHandle = active && x >= width - handleW - 10f * density &&
                    y >= cy - handleH && y <= cy + handleH
                if (!inEdge && !inHandle) return false
                t.stopFastScroll()
                lastTargetRow = -1
                pendingScrollPos = -1
                dragging = true
                onDragStateChanged?.invoke(true)
                showTemporarily()
                scrollFromY(y, immediate = true)
                removeCallbacks(dragIdleRunnable)
                postDelayed(dragIdleRunnable, 90)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                scrollFromY(y, immediate = false)
                removeCallbacks(dragIdleRunnable)
                postDelayed(dragIdleRunnable, 90)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                t.stopFastScroll()
                dragging = false
                lastTargetRow = -1
                pendingScrollPos = -1
                removeCallbacks(scrollApplyRunnable)
                scrollFramePosted = false
                removeCallbacks(dragIdleRunnable)
                onDragStateChanged?.invoke(false)
                postDelayed(hideRunnable, 1800)
                invalidate()
                return true
            }
        }
        return false
    }

    private fun scrollFromY(y: Float, immediate: Boolean) {
        val t = target ?: return
        val count = t.fastScrollItemCount()
        if (count <= 0) return

        val usable = (height - handleH - trackPad * 2f).coerceAtLeast(1f)
        val topY = trackPad + handleH / 2f
        thumbFraction = ((y - topY) / usable).coerceIn(0f, 1f)
        val span = t.fastScrollSpanCount().coerceAtLeast(1)
        val rawPos = (thumbFraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
        val targetRow = rawPos / span
        val snappedPos = (targetRow * span).coerceIn(0, count - 1)

        if (targetRow != lastTargetRow) {
            lastTargetRow = targetRow
            pendingScrollPos = snappedPos
            if (immediate) {
                t.fastScrollToPosition(snappedPos)
            } else if (!scrollFramePosted) {
                scrollFramePosted = true
                postOnAnimation(scrollApplyRunnable)
            }
            currentLabel = labelProvider?.invoke(snappedPos) ?: "${snappedPos + 1} / $count"
        }
    }
}
