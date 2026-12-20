package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onSingleTap: (() -> Unit)? = null
    var onDoubleTapOverride: (() -> Boolean)? = null

    private val mtx = Matrix()
    private val vals = FloatArray(9)
    private var minScale = 1f
    private var maxScale = 5f
    private var curScale = 1f
    private var baseScale = 1f

    private val lastTouch = PointF()
    private var dragging = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor
            val target = (curScale * factor).coerceIn(minScale, maxScale)
            val applied = target / curScale
            curScale = target
            mtx.postScale(applied, applied, detector.focusX, detector.focusY)
            fixTranslation()
            imageMatrix = mtx
            parent?.requestDisallowInterceptTouchEvent(curScale > 1.02f)
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (onDoubleTapOverride?.invoke() == true) return true
            val target = if (curScale > 1.2f) 1f else 2.5f
            val applied = target / curScale
            curScale = target
            mtx.postScale(applied, applied, e.x, e.y)
            fixTranslation()
            imageMatrix = mtx
            parent?.requestDisallowInterceptTouchEvent(curScale > 1.02f)
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        post { fitImage() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitImage()
    }

    fun resetZoom() {
        fitImage()
    }

    fun isZoomed(): Boolean = curScale > 1.02f

    fun getVisibleNormalizedRect(): RectF? {
        if (!isZoomed()) return null
        val d = drawable ?: return null
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return null

        val inv = Matrix()
        if (!mtx.invert(inv)) return null
        val rect = RectF(0f, 0f, vw, vh)
        inv.mapRect(rect)
        val left = (rect.left / dw).coerceIn(0f, 1f)
        val top = (rect.top / dh).coerceIn(0f, 1f)
        val right = (rect.right / dw).coerceIn(0f, 1f)
        val bottom = (rect.bottom / dh).coerceIn(0f, 1f)
        if (right - left <= 0.01f || bottom - top <= 0.01f) return null
        return RectF(left, top, right, bottom)
    }

    private fun fitImage() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        val s = minOf(vw / dw, vh / dh)
        baseScale = s
        curScale = 1f
        mtx.reset()
        mtx.postScale(s, s)
        val dx = (vw - dw * s) / 2f
        val dy = (vh - dh * s) / 2f
        mtx.postTranslate(dx, dy)
        imageMatrix = mtx
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun fixTranslation() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat() * baseScale * curScale
        val dh = d.intrinsicHeight.toFloat() * baseScale * curScale
        mtx.getValues(vals)
        val tx = vals[Matrix.MTRANS_X]
        val ty = vals[Matrix.MTRANS_Y]

        val fixX = when {
            dw <= vw -> (vw - dw) / 2f - tx
            tx > 0f -> -tx
            tx + dw < vw -> vw - (tx + dw)
            else -> 0f
        }
        val fixY = when {
            dh <= vh -> (vh - dh) / 2f - ty
            ty > 0f -> -ty
            ty + dh < vh -> vh - (ty + dh)
            else -> 0f
        }
        if (fixX != 0f || fixY != 0f) mtx.postTranslate(fixX, fixY)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouch.set(event.x, event.y)
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(curScale > 1.02f)
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging && !scaleDetector.isInProgress && curScale > 1.02f && event.pointerCount == 1) {
                    val dx = event.x - lastTouch.x
                    val dy = event.y - lastTouch.y
                    mtx.postTranslate(dx, dy)
                    fixTranslation()
                    imageMatrix = mtx
                    lastTouch.set(event.x, event.y)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(curScale > 1.02f)
            }
        }
        return true
    }
}
