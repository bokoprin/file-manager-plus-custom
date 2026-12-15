package com.shinsuke.filemanager

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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
import java.util.concurrent.Executors

data class ViewerItem(
    val id: Long,
    val name: String,
    val path: String?,
    val uri: Uri?,
    val size: Long,
    val mtime: Long,
    val mime: String?
)

object ViewerSession {
    val items = ArrayList<ViewerItem>()
    var startIndex: Int = 0
}

class ImageViewerActivity : AppCompatActivity() {

    private lateinit var pager: RecyclerView
    private lateinit var layoutMgr: LinearLayoutManager
    private lateinit var adapter: ViewerAdapter
    private lateinit var thumbStrip: RecyclerView
    private lateinit var thumbMgr: LinearLayoutManager
    private lateinit var thumbAdapter: ThumbStripAdapter
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var tvTitle: TextView
    private lateinit var tvCounter: TextView
    private lateinit var tvInfo: TextView

    private val items = ArrayList<ViewerItem>()
    private var currentPos = 0
    private var barsVisible = true
    private var maxDim = 2048
    private var draggingStrip = false

    private val exec = Executors.newFixedThreadPool(3)
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_viewer)

        val dm = resources.displayMetrics
        maxDim = maxOf(dm.widthPixels, dm.heightPixels, 1920).coerceAtMost(2560)

        items.addAll(ViewerSession.items)
        if (items.isEmpty()) {
            finish()
            return
        }
        currentPos = ViewerSession.startIndex.coerceIn(0, items.size - 1)

        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        tvTitle = findViewById(R.id.tvTitle)
        tvCounter = findViewById(R.id.tvCounter)
        tvInfo = findViewById(R.id.tvInfo)
        pager = findViewById(R.id.pager)
        thumbStrip = findViewById(R.id.thumbStrip)

        layoutMgr = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        pager.layoutManager = layoutMgr
        PagerSnapHelper().attachToRecyclerView(pager)
        adapter = ViewerAdapter()
        pager.adapter = adapter
        pager.scrollToPosition(currentPos)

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
                    if (pos != RecyclerView.NO_POSITION && pos != currentPos) {
                        val old = currentPos
                        currentPos = pos
                        updateOverlayInfo()
                        prefetchAround(pos)
                        thumbAdapter.notifyItemChanged(old)
                        thumbAdapter.notifyItemChanged(pos)
                        scrollThumbToCenter(pos, smooth = true)
                    }
                }
            }
        })

        thumbStrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                draggingStrip = newState != RecyclerView.SCROLL_STATE_IDLE
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    prefetchAround(currentPos)
                }
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!draggingStrip) return
                val centerX = rv.width / 2
                var bestPos = RecyclerView.NO_POSITION
                var bestDist = Int.MAX_VALUE
                for (i in 0 until rv.childCount) {
                    val child = rv.getChildAt(i)
                    val childCenter = (child.left + child.right) / 2
                    val dist = kotlin.math.abs(childCenter - centerX)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestPos = rv.getChildAdapterPosition(child)
                    }
                }
                if (bestPos != RecyclerView.NO_POSITION && bestPos != currentPos) {
                    val old = currentPos
                    currentPos = bestPos
                    pager.scrollToPosition(bestPos)
                    updateOverlayInfo()
                    thumbAdapter.notifyItemChanged(old)
                    thumbAdapter.notifyItemChanged(bestPos)
                }
            }
        })

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnShare).setOnClickListener { shareCurrent() }
        findViewById<View>(R.id.btnOpenExternal).setOnClickListener { openExternalCurrent() }
        findViewById<View>(R.id.btnDelete).setOnClickListener { deleteCurrent() }

        updateOverlayInfo()
        prefetchAround(currentPos)
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdownNow()
        cache.evictAll()
    }

    private fun scrollThumbToCenter(pos: Int, smooth: Boolean) {
        if (pos !in items.indices) return
        val thumbSizePx = (58f * resources.displayMetrics.density).toInt()
        val offset = ((thumbStrip.width - thumbSizePx) / 2).coerceAtLeast(0)
        if (smooth) {
            thumbStrip.post { thumbMgr.scrollToPositionWithOffset(pos, offset) }
        } else {
            thumbMgr.scrollToPositionWithOffset(pos, offset)
        }
    }

    private fun jumpTo(pos: Int) {
        if (pos !in items.indices || pos == currentPos) return
        val old = currentPos
        currentPos = pos
        pager.scrollToPosition(pos)
        updateOverlayInfo()
        prefetchAround(pos)
        thumbAdapter.notifyItemChanged(old)
        thumbAdapter.notifyItemChanged(pos)
        scrollThumbToCenter(pos, smooth = true)
    }

    private fun toggleBars() {
        barsVisible = !barsVisible
        val vis = if (barsVisible) View.VISIBLE else View.GONE
        topBar.visibility = vis
        bottomBar.visibility = vis
    }

    private fun updateOverlayInfo() {
        if (items.isEmpty()) return
        val item = items[currentPos]
        tvTitle.text = item.name
        tvCounter.text = "${currentPos + 1} / ${items.size}"
        tvInfo.text = Util.formatSize(item.size)
        val path = item.path
        if (path != null) {
            val pos = currentPos
            lifecycleScope.launch {
                val info = withContext(Dispatchers.IO) { FmCore.imageInfo(path) }
                if (pos == currentPos && info.isNotEmpty()) {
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
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        try {
                            if (item.id >= 0) {
                                val u = item.uri ?: MediaStore.Images.Media.EXTERNAL_CONTENT_URI.buildUpon()
                                    .appendPath(item.id.toString()).build()
                                contentResolver.delete(u, null, null) > 0
                            } else {
                                item.path?.let { File(it).delete() } ?: false
                            }
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    if (ok) {
                        cache.remove(keyFor(item))
                        items.removeAt(currentPos)
                        if (items.isEmpty()) {
                            finish()
                        } else {
                            if (currentPos >= items.size) currentPos = items.size - 1
                            adapter.notifyDataSetChanged()
                            thumbAdapter.notifyDataSetChanged()
                            pager.scrollToPosition(currentPos)
                            scrollThumbToCenter(currentPos, smooth = false)
                            updateOverlayInfo()
                        }
                    } else {
                        Util.toast(this@ImageViewerActivity, "削除失敗")
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun keyFor(item: ViewerItem): String = "${item.id}:${item.path ?: item.uri ?: item.name}"

    private fun prefetchAround(pos: Int) {
        val indices = listOf(pos - 1, pos + 1, pos - 2, pos + 2)
        for (idx in indices) {
            if (idx in items.indices) {
                val it = items[idx]
                val k = keyFor(it)
                if (cache.get(k) == null) {
                    exec.execute {
                        decodeItem(this, it)?.let { bmp -> cache.put(k, bmp) }
                    }
                }
            }
        }
    }

    private fun decodeItem(ctx: Context, item: ViewerItem): Bitmap? {
        val path = item.path
        if (path != null && File(path).canRead()) {
            val raw = FmCore.decodeImage(path, maxDim)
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
            // Fallback to BitmapFactory (e.g. HEIC)
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, opts)
                var sample = 1
                while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
                    sample *= 2
                }
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.let { return it }
            } catch (_: Throwable) {
            }
        }
        val uri = uriFor(item) ?: return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) {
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
            }
            return ViewerVH(ziv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewerVH, position: Int) {
            val item = items[position]
            val key = keyFor(item)
            holder.img.tag = key
            holder.img.resetZoom()
            val cached = cache.get(key)
            if (cached != null) {
                holder.img.setImageBitmap(cached)
            } else {
                holder.img.setImageDrawable(null)
                exec.execute {
                    val bmp = decodeItem(this@ImageViewerActivity, item)
                    if (bmp != null) {
                        cache.put(key, bmp)
                        holder.img.post {
                            if (holder.img.tag == key) {
                                holder.img.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
        }
    }

    private class ViewerVH(val img: ZoomImageView) : RecyclerView.ViewHolder(img)

    private inner class ThumbStripAdapter : RecyclerView.Adapter<ThumbVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbVH {
            val v = layoutInflater.inflate(R.layout.item_viewer_thumb, parent, false)
            return ThumbVH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ThumbVH, position: Int) {
            val item = items[position]
            val key = "strip:${keyFor(item)}"
            holder.thumb.tag = key
            holder.border.visibility = if (position == currentPos) View.VISIBLE else View.GONE
            val uri = if (item.id >= 0) Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES) else item.uri
            ThumbLoader.load(this@ImageViewerActivity, key, MediaBrowserActivity.M_IMAGES, holder.thumb, uri, item.path)
            holder.itemView.setOnClickListener { jumpTo(position) }
        }
    }

    private class ThumbVH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: android.widget.ImageView = v.findViewById(R.id.thumb)
        val border: View = v.findViewById(R.id.border)
    }
}
