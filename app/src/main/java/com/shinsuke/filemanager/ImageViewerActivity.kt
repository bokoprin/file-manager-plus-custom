package com.shinsuke.filemanager

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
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
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
    private lateinit var scrubPreview: ImageView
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
    private var lastDir = 0
    private var scrubStepCount = 0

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

    private val midLifoQueue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable): Boolean = super.offerFirst(e)
        override fun offer(e: Runnable, timeout: Long, unit: TimeUnit): Boolean =
            super.offerFirst(e, timeout, unit)
        override fun take(): Runnable = super.takeFirst()
        override fun poll(): Runnable? = super.pollFirst()
        override fun poll(timeout: Long, unit: TimeUnit): Runnable? = super.pollFirst(timeout, unit)
    }
    private val midExec = ThreadPoolExecutor(4, 4, 30L, TimeUnit.SECONDS, midLifoQueue)
    private val midGen = AtomicInteger(0)

    private val fullCache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val midCache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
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
        val restoredPos = savedInstanceState?.getInt("viewer_pos", ViewerSession.startIndex) ?: ViewerSession.startIndex
        currentPos = restoredPos.coerceIn(0, items.size - 1)

        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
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
                    if (pos != RecyclerView.NO_POSITION && pos != currentPos) {
                        val old = currentPos
                        lastDir = if (pos > old) 1 else -1
                        currentPos = pos
                        updateOverlayInfo()
                        prefetchAround(pos, lastDir)
                        thumbAdapter.notifyItemChanged(old)
                        thumbAdapter.notifyItemChanged(pos)
                        scrollThumbToCenter(pos, smooth = true)
                    }
                }
            }
        })

        thumbStrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                val wasDragging = draggingStrip
                draggingStrip = newState != RecyclerView.SCROLL_STATE_IDLE
                if (draggingStrip && !wasDragging) {
                    scrubStepCount = 0
                    clearFullDecodeQueue()
                    showScrubPreview(currentPos)
                } else if (!draggingStrip && wasDragging) {
                    clearFullDecodeQueue()
                    val pos = currentPos
                    layoutMgr.scrollToPositionWithOffset(pos, 0)
                    val item = items.getOrNull(pos)
                    if (item != null) {
                        val fKey = keyFor(item)
                        val cached = fullCache.get(fKey)
                        if (cached != null) {
                            scrubPreview.setImageBitmap(cached)
                            adapter.notifyItemChanged(pos)
                            pager.post { if (!draggingStrip) scrubPreview.visibility = View.GONE }
                        } else {
                            val gen = viewerGen.get()
                            viewerExec.execute {
                                if (gen != viewerGen.get() || draggingStrip || currentPos != pos) return@execute
                                val bmp = decodeItem(this@ImageViewerActivity, item) ?: run {
                                    runOnUiThread {
                                        if (!draggingStrip && currentPos == pos) scrubPreview.visibility = View.GONE
                                    }
                                    return@execute
                                }
                                fullCache.put(fKey, bmp)
                                runOnUiThread {
                                    if (!draggingStrip && currentPos == pos) {
                                        scrubPreview.setImageBitmap(bmp)
                                        adapter.notifyItemChanged(pos)
                                        pager.post { if (!draggingStrip) scrubPreview.visibility = View.GONE }
                                    }
                                }
                            }
                        }
                    } else {
                        scrubPreview.visibility = View.GONE
                    }
                    prefetchAround(pos, lastDir)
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
                    lastDir = if (bestPos > old) 1 else -1
                    currentPos = bestPos
                    updateOverlayInfo()
                    showScrubPreview(bestPos)
                    thumbAdapter.notifyItemChanged(old)
                    thumbAdapter.notifyItemChanged(bestPos)
                    scrubStepCount++
                    if (scrubStepCount % 6 == 0) {
                        prefetchMid(bestPos, lastDir, 16, 4)
                        prefetchThumbnails(bestPos, lastDir, 40, 8)
                    }
                }
            }
        })

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnShare).setOnClickListener { shareCurrent() }
        findViewById<View>(R.id.btnOpenExternal).setOnClickListener { openExternalCurrent() }
        findViewById<View>(R.id.btnDelete).setOnClickListener { deleteCurrent() }

        updateOverlayInfo()
        prefetchAround(currentPos, 0)
    }

    override fun onDestroy() {
        super.onDestroy()
        clearFullDecodeQueue()
        midGen.incrementAndGet()
        midLifoQueue.clear()
        viewerExec.shutdownNow()
        midExec.shutdownNow()
        fullCache.evictAll()
        midCache.evictAll()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("viewer_pos", currentPos)
    }

    private fun clearFullDecodeQueue() {
        viewerGen.incrementAndGet()
        viewerLifoQueue.clear()
    }

    private fun showScrubPreview(pos: Int) {
        val item = items.getOrNull(pos) ?: return
        scrubPreview.visibility = View.VISIBLE
        val fKey = keyFor(item)
        scrubPreview.setTag(R.id.scrubPreview, fKey)
        fullCache.get(fKey)?.let {
            scrubPreview.tag = null
            scrubPreview.setImageBitmap(it)
            return
        }
        midCache.get(fKey)?.let {
            scrubPreview.tag = null
            scrubPreview.setImageBitmap(it)
            return
        }
        val tKey = thumbKeyFor(item)
        scrubPreview.tag = tKey
        val cachedThumb = ThumbEngine.getCachedOrMicroSync(tKey)
        if (cachedThumb != null) {
            scrubPreview.setImageBitmap(cachedThumb)
        } else {
            val uri = if (item.id >= 0) Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES) else item.uri
            ThumbEngine.load(this, tKey, MediaBrowserActivity.M_IMAGES, scrubPreview, uri, item.path, 224)
        }
        val mGen = midGen.get()
        midExec.execute {
            if (mGen != midGen.get() || scrubPreview.getTag(R.id.scrubPreview) != fKey) return@execute
            val bmp = decodeMid(this, item) ?: return@execute
            midCache.put(fKey, bmp)
            if (scrubPreview.getTag(R.id.scrubPreview) == fKey && draggingStrip) {
                scrubPreview.post {
                    if (scrubPreview.getTag(R.id.scrubPreview) == fKey && draggingStrip) {
                        scrubPreview.tag = null
                        scrubPreview.setImageBitmap(bmp)
                    }
                }
            }
        }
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
        clearFullDecodeQueue()
        layoutMgr.scrollToPositionWithOffset(pos, 0)
        updateOverlayInfo()
        prefetchAround(pos, lastDir)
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
        val targetKey = keyFor(item)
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
                        setResult(RESULT_OK)
                        fullCache.remove(targetKey)
                        midCache.remove(targetKey)
                        val idx = items.indexOfFirst { keyFor(it) == targetKey }
                        if (idx >= 0) items.removeAt(idx)
                        ViewerSession.items.removeAll { keyFor(it) == targetKey }
                        if (items.isEmpty()) {
                            finish()
                        } else {
                            if (currentPos >= items.size) currentPos = items.size - 1
                            adapter.notifyDataSetChanged()
                            thumbAdapter.notifyDataSetChanged()
                            pager.scrollToPosition(currentPos)
                            scrollThumbToCenter(currentPos, smooth = false)
                            updateOverlayInfo()
                            prefetchAround(currentPos, 0)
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

    private fun thumbKeyFor(item: ViewerItem): String =
        "v3:${MediaBrowserActivity.M_IMAGES}:${item.id}:${item.mtime}:${item.size}:${item.path ?: item.name}"

    private fun prefetchAround(pos: Int, dir: Int) {
        val d = if (dir == 0) 1 else dir
        val fullIndices = listOf(pos + d, pos - d, pos + 2 * d, pos - 2 * d, pos + 3 * d)
        val gen = viewerGen.get()
        for (idx in fullIndices) {
            if (idx in items.indices) {
                val it = items[idx]
                val k = keyFor(it)
                if (fullCache.get(k) == null) {
                    viewerExec.execute {
                        if (gen != viewerGen.get() || draggingStrip) return@execute
                        decodeItem(this, it)?.let { bmp -> fullCache.put(k, bmp) }
                    }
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
        midLifoQueue.clear()
        val mGen = midGen.get()
        val maxStep = maxOf(ahead, behind)
        for (step in 1..maxStep) {
            if (step <= ahead) {
                val fIdx = pos + step * d
                if (fIdx in items.indices) {
                    val it = items[fIdx]
                    val k = keyFor(it)
                    if (midCache.get(k) == null && fullCache.get(k) == null) {
                        midExec.execute {
                            if (mGen != midGen.get()) return@execute
                            decodeMid(this, it)?.let { bmp -> midCache.put(k, bmp) }
                        }
                    }
                }
            }
            if (step <= behind) {
                val bIdx = pos - step * d
                if (bIdx in items.indices) {
                    val it = items[bIdx]
                    val k = keyFor(it)
                    if (midCache.get(k) == null && fullCache.get(k) == null) {
                        midExec.execute {
                            if (mGen != midGen.get()) return@execute
                            decodeMid(this, it)?.let { bmp -> midCache.put(k, bmp) }
                        }
                    }
                }
            }
        }
    }

    private fun decodeMid(ctx: Context, item: ViewerItem): Bitmap? {
        val midDim = 512
        val path = item.path
        if (path != null && File(path).canRead()) {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= midDim &&
                        bounds.outHeight / (sample * 2) >= midDim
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
        val uri = uriFor(item) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                while (bounds.outWidth / (sample * 2) >= midDim &&
                    bounds.outHeight / (sample * 2) >= midDim
                ) {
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

    private fun decodeItem(ctx: Context, item: ViewerItem): Bitmap? {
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
                        if (w > maxDim || h > maxDim) {
                            val scale = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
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
            val cached = fullCache.get(key)
            if (cached != null) {
                holder.img.setImageBitmap(cached)
                return
            }
            // Progressive stage 1: show cached thumbnail immediately so screen is never black
            val thumbBmp = ThumbEngine.getCached(thumbKeyFor(item))
            if (thumbBmp != null) {
                holder.img.setImageBitmap(thumbBmp)
            } else {
                holder.img.setImageDrawable(null)
            }
            if (draggingStrip) return

            val gen = viewerGen.get()
            viewerExec.execute {
                if (gen != viewerGen.get() || holder.img.tag != key || draggingStrip) return@execute
                val bmp = decodeItem(this@ImageViewerActivity, item) ?: return@execute
                fullCache.put(key, bmp)
                if (holder.img.tag == key) {
                    holder.img.post {
                        if (holder.img.tag == key) {
                            holder.img.setImageBitmap(bmp)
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
            return ThumbVH(v).apply {
                itemView.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) jumpTo(pos)
                }
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ThumbVH, position: Int) {
            val item = items[position]
            val key = thumbKeyFor(item)
            holder.thumb.tag = key
            holder.border.visibility = if (position == currentPos) View.VISIBLE else View.GONE
            val syncBmp = ThumbEngine.getCachedOrMicroSync(key)
            if (syncBmp != null) {
                holder.thumb.setImageBitmap(syncBmp)
                return
            }
            val uri = if (item.id >= 0) Media.uriFor(item.id, MediaBrowserActivity.M_IMAGES) else item.uri
            ThumbEngine.load(this@ImageViewerActivity, key, MediaBrowserActivity.M_IMAGES, holder.thumb, uri, item.path, 64)
        }
    }

    private class ThumbVH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val border: View = v.findViewById(R.id.border)
    }
}
