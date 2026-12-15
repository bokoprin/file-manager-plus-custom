package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

class SquareImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private var suppressLayout = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }

    override fun requestLayout() {
        if (suppressLayout) {
            invalidate()
            return
        }
        super.requestLayout()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        val block = width > 0 && height > 0
        if (block) suppressLayout = true
        try {
            super.setImageDrawable(drawable)
        } finally {
            suppressLayout = false
        }
    }

    override fun setImageBitmap(bm: Bitmap?) {
        val block = width > 0 && height > 0
        if (block) suppressLayout = true
        try {
            super.setImageBitmap(bm)
        } finally {
            suppressLayout = false
        }
    }

    override fun setImageResource(resId: Int) {
        val block = width > 0 && height > 0
        if (block) suppressLayout = true
        try {
            super.setImageResource(resId)
        } finally {
            suppressLayout = false
        }
    }
}
