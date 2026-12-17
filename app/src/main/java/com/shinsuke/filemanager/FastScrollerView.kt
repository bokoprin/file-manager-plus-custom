package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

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

    var onDragStateChanged: ((Boolean) -> Unit)? = null
    var onDragIdle: (() -> Unit)? = null

    private var recycler: RecyclerView? = null
    private var labelProvider: ((Int) -> String)? = null

    private var thumbFraction = 0f
    private var dragging = false
    private var active = false
    private var currentLabel = ""

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(4f * density, 0f, 1.5f * density, 0x44000000)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF424242.toInt()
        style = Paint.Style.FILL
    }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDD212121.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val arrowPath = Path()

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

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        alpha = 0f
    }

    fun attach(rv: RecyclerView, provider: (Int) -> String) {
        recycler = rv
        labelProvider = provider
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dragging) return
                if (!canScroll(recyclerView)) {
                    hideImmediately()
                    return
                }
                val range = recyclerView.computeVerticalScrollRange()
                val extent = recyclerView.computeVerticalScrollExtent()
                val offset = recyclerView.computeVerticalScrollOffset()
                val denom = (range - extent).coerceAtLeast(1)
                thumbFraction = (offset.toFloat() / denom).coerceIn(0f, 1f)
                showTemporarily()
                invalidate()
            }
        })
    }

    private fun canScroll(rv: RecyclerView): Boolean {
        val count = rv.adapter?.itemCount ?: 0
        if (count <= 0) return false
        return rv.computeVerticalScrollRange() > rv.computeVerticalScrollExtent() + (24f * density)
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
        val rv = recycler ?: return
        if (!canScroll(rv)) return

        val cy = thumbCenterY()
        val left = width - handleW
        val top = cy - handleH / 2f
        val r = handleH / 2f

        // Pill handle anchored to right edge
        rect.set(left, top, width + r, top + handleH)
        canvas.drawRoundRect(rect, r, r, handlePaint)

        // Up & Down arrows inside pill
        val cx = left + handleW * 0.48f
        val aw = 4.5f * density
        val ah = 4f * density
        val upCy = cy - 8f * density
        arrowPath.reset()
        arrowPath.moveTo(cx, upCy - ah)
        arrowPath.lineTo(cx - aw, upCy + ah * 0.6f)
        arrowPath.lineTo(cx + aw, upCy + ah * 0.6f)
        arrowPath.close()
        canvas.drawPath(arrowPath, arrowPaint)

        val dnCy = cy + 8f * density
        arrowPath.reset()
        arrowPath.moveTo(cx, dnCy + ah)
        arrowPath.lineTo(cx - aw, dnCy - ah * 0.6f)
        arrowPath.lineTo(cx + aw, dnCy - ah * 0.6f)
        arrowPath.close()
        canvas.drawPath(arrowPath, arrowPaint)

        // Bubble label while dragging
        if (dragging && currentLabel.isNotEmpty()) {
            val lines = currentLabel.split('\n')
            var maxW = 0f
            for (l in lines) {
                val w = textPaint.measureText(l)
                if (w > maxW) maxW = w
            }
            val padX = 14f * density
            val padY = 9f * density
            val lineH = textPaint.fontSpacing
            val bw = maxW + padX * 2f
            val bh = lineH * lines.size + padY * 2f
            val bRight = left - bubbleGap
            val bLeft = (bRight - bw).coerceAtLeast(8f * density)
            val bTop = (cy - bh / 2f).coerceIn(8f * density, (height - bh - 8f * density).coerceAtLeast(8f * density))
            rect.set(bLeft, bTop, bLeft + bw, bTop + bh)
            val br = 12f * density
            canvas.drawRoundRect(rect, br, br, bubblePaint)

            val fm = textPaint.fontMetrics
            var ty = bTop + padY - fm.ascent
            val textCx = bLeft + bw / 2f
            for (l in lines) {
                canvas.drawText(l, textCx, ty, textPaint)
                ty += lineH
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val rv = recycler ?: return false
        if (!canScroll(rv)) return false

        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val inEdge = x >= width - edgeTouchW
                val cy = thumbCenterY()
                val inHandle = active && x >= width - handleW - 10f * density &&
                    y >= cy - handleH && y <= cy + handleH
                if (!inEdge && !inHandle) return false
                rv.stopScroll()
                dragging = true
                onDragStateChanged?.invoke(true)
                showTemporarily()
                scrollFromY(y)
                removeCallbacks(dragIdleRunnable)
                postDelayed(dragIdleRunnable, 120)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                scrollFromY(y)
                removeCallbacks(dragIdleRunnable)
                postDelayed(dragIdleRunnable, 120)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                rv.stopScroll()
                dragging = false
                removeCallbacks(dragIdleRunnable)
                onDragStateChanged?.invoke(false)
                postDelayed(hideRunnable, 1800)
                invalidate()
                return true
            }
        }
        return false
    }

    private fun scrollFromY(y: Float) {
        val rv = recycler ?: return
        val count = rv.adapter?.itemCount ?: return
        if (count <= 0) return

        val usable = (height - handleH - trackPad * 2f).coerceAtLeast(1f)
        val topY = trackPad + handleH / 2f
        thumbFraction = ((y - topY) / usable).coerceIn(0f, 1f)
        val targetPos = (thumbFraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
        val lm = rv.layoutManager as? LinearLayoutManager
        if (lm != null) {
            lm.scrollToPositionWithOffset(targetPos, 0)
        } else {
            rv.scrollToPosition(targetPos)
        }
        currentLabel = labelProvider?.invoke(targetPos) ?: "${targetPos + 1} / $count"
    }
}
