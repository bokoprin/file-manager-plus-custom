package com.shinsuke.filemanager

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class MediaBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val M_IMAGES = 0
        const val M_VIDEOS = 1
        const val M_AUDIO = 2
        const val M_DOCS = 3
        const val M_RECENT = 4
    }

    private var mode = M_IMAGES
    private var showFolders = false
    private var currentBucket: MediaBucket? = null
    private var query = ""

    private val allBuckets = ArrayList<MediaBucket>()
    private val filteredBuckets = ArrayList<MediaBucket>()
    private val allRows = ArrayList<MediaRow>()
    private val filteredRows = ArrayList<MediaRow>()
    private val displayEntries = ArrayList<GridEntry>()

    private val spanSteps = intArrayOf(2, 3, 4, 5, 6, 8, 10, 11)
    private var pinchScale = 1f
    private var isPinching = false
    private var glFallback = false

    private val selected = LinkedHashMap<String, MediaRow>()
    private var actionMode: ActionMode? = null

    private lateinit var recycler: RecyclerView
    private lateinit var virtualGrid: VirtualMediaGridView
    private lateinit var glGridStub: android.view.ViewStub
    private var glGrid: GlMediaGridView? = null
    private lateinit var fastScroller: FastScrollerView
    private var pendingRestoreBucketId: String? = null
    private var pendingRestorePos: Int = 0
    private val loadGen = java.util.concurrent.atomic.AtomicInteger(0)
    private var queryCancelSignal: android.os.CancellationSignal? = null
    private lateinit var loadingView: ProgressBar
    private lateinit var emptyBox: View
    private lateinit var emptyView: TextView
    private lateinit var btnGrantPerm: Button
    private lateinit var tvSep2: View
    private lateinit var tvFolder: TextView
    private lateinit var spacer: View
    private lateinit var btnUp: View
    private lateinit var selectionBar: View
    private lateinit var pasteBar: View
    private lateinit var btnActRename: View

    private lateinit var folderAdapter: FolderAdapter
    private lateinit var mediaAdapter: MediaAdapter

    private var loadJob: Job? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { reload() }

    private val viewerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            MediaCache.invalidateAll()
            reload()
        }
    }

    private val deleteReqLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            MediaCache.invalidateAll()
            reload()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_media)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)

        mode = intent.getIntExtra(EXTRA_MODE, M_IMAGES)
        showFolders = savedInstanceState?.getBoolean("show_folders", supportsFolders()) ?: supportsFolders()
        query = savedInstanceState?.getString("query", "") ?: ""
        pendingRestoreBucketId = savedInstanceState?.getString("bucket_id")
        pendingRestorePos = savedInstanceState?.getInt("scroll_pos", 0) ?: 0

        recycler = findViewById(R.id.list)
        recycler.itemAnimator = null
        recycler.setHasFixedSize(true)
        recycler.setItemViewCacheSize(120)
        recycler.recycledViewPool.setMaxRecycledViews(1, 360)
        virtualGrid = findViewById(R.id.virtualGrid)
        virtualGrid.onItemClick = { row -> onClickRow(row) }
        virtualGrid.onItemLongClick = { row -> startSelection(row) }
        virtualGrid.onPinchSpanDelta = { delta -> changeGridSpan(delta) }
        virtualGrid.onScrollChanged = {
            if (useVirtualGrid()) fastScroller.onExternalScrollChanged()
        }
        glGridStub = findViewById(R.id.glGridStub)
        loadingView = findViewById(R.id.loading)
        emptyBox = findViewById(R.id.emptyBox)
        emptyView = findViewById(R.id.empty)
        btnGrantPerm = findViewById(R.id.btnGrantPerm)
        tvSep2 = findViewById(R.id.tvSep2)
        tvFolder = findViewById(R.id.tvFolder)
        spacer = findViewById(R.id.spacer)
        btnUp = findViewById(R.id.btnUp)
        selectionBar = findViewById(R.id.selectionBar)
        pasteBar = findViewById(R.id.pasteBar)
        btnActRename = findViewById(R.id.btnActRename)

        findViewById<View>(R.id.btnActCopy).setOnClickListener { copyOrMoveSelection(false) }
        findViewById<View>(R.id.btnActMove).setOnClickListener { copyOrMoveSelection(true) }
        btnActRename.setOnClickListener {
            if (selected.size == 1) renameSelected(selected.values.first())
        }
        findViewById<View>(R.id.btnActDelete).setOnClickListener { confirmDeleteSelected() }
        findViewById<View>(R.id.btnActMore).setOnClickListener { showMoreSelectionDialog() }
        findViewById<View>(R.id.btnPasteCancel).setOnClickListener {
            FileClipboard.clear()
            updatePasteBar()
        }
        findViewById<View>(R.id.btnPasteExec).setOnClickListener { executePaste() }

        val ivCat = findViewById<ImageView>(R.id.ivCat)
        ivCat.setImageResource(
            when (mode) {
                M_IMAGES -> R.drawable.ic_image
                M_VIDEOS -> R.drawable.ic_video
                M_AUDIO -> R.drawable.ic_audio
                M_DOCS -> R.drawable.ic_doc
                else -> R.drawable.ic_recent
            }
        )
        findViewById<View>(R.id.btnHome).setOnClickListener { finish() }
        ivCat.setOnClickListener {
            if (currentBucket != null) {
                actionMode?.finish()
                currentBucket = null
                reload()
            }
        }
        btnUp.setOnClickListener {
            if (currentBucket != null) {
                actionMode?.finish()
                currentBucket = null
                reload()
            }
        }
        btnGrantPerm.setOnClickListener { openPermissionSettings() }

        folderAdapter = FolderAdapter()
        mediaAdapter = MediaAdapter()

        fastScroller = findViewById(R.id.fastScroller)
        fastScroller.attach(recycler, fastScrollLabelProvider)
        fastScroller.onDragStateChanged = { dragging ->
            ThumbEngine.setFastScrolling(dragging)
            ThumbEngine.setScrolling(dragging)
            when {
                useGlGrid() -> glGrid?.setExternalFastScrolling(dragging)
                useVirtualGrid() -> virtualGrid.setExternalFastScrolling(dragging)
                !dragging -> refreshVisibleAndPrefetch(forceDiskDecode = true)
            }
        }
        fastScroller.onDragIdle = {
            when {
                useGlGrid() -> glGrid?.setExternalFastScrolling(false)
                useVirtualGrid() -> virtualGrid.setExternalFastScrolling(false)
                else -> refreshVisibleAndPrefetch(forceDiskDecode = true)
            }
        }

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (isShowingFolderList() || !isGridCategory() || Prefs.mediaViewMode == 0 || Prefs.mediaViewMode == 2) {
                    return false
                }
                isPinching = true
                pinchScale = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchScale *= detector.scaleFactor
                if (pinchScale < 0.82f) {
                    changeGridSpan(1)
                    pinchScale = 1f
                } else if (pinchScale > 1.22f) {
                    changeGridSpan(-1)
                    pinchScale = 1f
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
                pinchScale = 1f
            }
        })

        recycler.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (event.pointerCount >= 2 || isPinching) {
                if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
                    event.actionMasked == android.view.MotionEvent.ACTION_CANCEL
                ) {
                    isPinching = false
                }
                true
            } else {
                false
            }
        }

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var lastScrollNs = 0L

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy == 0) return
                val now = System.nanoTime()
                val dtMs = ((now - lastScrollNs) / 1_000_000L).coerceAtLeast(1L)
                lastScrollNs = now
                val vel = kotlin.math.abs(dy) * 1000f / dtMs
                val h = rv.height.coerceAtLeast(1)
                if (vel > h * 2.5f) {
                    ThumbEngine.setFastScrolling(true)
                    ThumbEngine.setScrolling(true)
                } else if (vel < h * 0.8f) {
                    ThumbEngine.setFastScrolling(false)
                }
            }

            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    ThumbEngine.setFastScrolling(false)
                    ThumbEngine.setScrolling(false)
                    refreshVisibleAndPrefetch()
                } else if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    ThumbEngine.setScrolling(true)
                }
            }
        })

        ensureMediaPermission()
        reload()
    }

    private fun hasMediaPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            if (Media.hasAllAccess(this)) return true
            return when (mode) {
                M_IMAGES -> ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                M_VIDEOS -> ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                M_AUDIO -> ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
                else -> ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
            }
        }
        if (Build.VERSION.SDK_INT >= 30 && Media.hasAllAccess(this)) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureMediaPermission() {
        if (hasMediaPermission()) return
        val perms = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        permLauncher.launch(perms)
    }

    private fun openPermissionSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return
            } catch (_: Throwable) {
            }
        }
        ensureMediaPermission()
    }

    private fun supportsFolders(): Boolean = mode == M_IMAGES || mode == M_VIDEOS || mode == M_AUDIO

    private fun isShowingFolderList(): Boolean = showFolders && currentBucket == null

    private fun baseTitle(): String = when (mode) {
        M_IMAGES -> getString(R.string.images)
        M_VIDEOS -> getString(R.string.video)
        M_AUDIO -> getString(R.string.audio)
        M_DOCS -> getString(R.string.documents)
        else -> getString(R.string.recent)
    }

    private fun updateHeader() {
        val b = currentBucket
        supportActionBar?.title = baseTitle()
        if (b != null) {
            tvSep2.visibility = View.VISIBLE
            tvFolder.visibility = View.VISIBLE
            tvFolder.text = b.name
            spacer.visibility = View.GONE
            btnUp.visibility = View.VISIBLE
        } else {
            tvSep2.visibility = View.GONE
            tvFolder.visibility = View.GONE
            spacer.visibility = View.VISIBLE
            btnUp.visibility = View.GONE
        }
        invalidateOptionsMenu()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (actionMode != null) {
            actionMode?.finish()
            return true
        }
        if (currentBucket != null) {
            currentBucket = null
            reload()
            return true
        }
        finish()
        return true
    }

    override fun onBackPressed() {
        if (actionMode != null) {
            actionMode?.finish()
        } else if (currentBucket != null) {
            currentBucket = null
            reload()
        } else {
            super.onBackPressed()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_media, menu)
        val sv = menu.findItem(R.id.media_search)?.actionView as? SearchView
        sv?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?): Boolean = true
            override fun onQueryTextChange(q: String?): Boolean {
                query = q ?: ""
                applyFilter()
                return true
            }
        })
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val toggle = menu.findItem(R.id.media_toggle_view)
        toggle.isVisible = supportsFolders() && currentBucket == null
        toggle.title = if (showFolders) getString(R.string.show_all_files) else getString(R.string.show_folders)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.media_view_options -> {
                showViewOptionsDialog()
                true
            }
            R.id.media_toggle_view -> {
                showFolders = !showFolders
                currentBucket = null
                reload()
                true
            }
            R.id.media_refresh -> {
                MediaCache.invalidateMode(mode)
                reload()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun gridSpanForFolders(): Int {
        if (mode == M_AUDIO) return 1
        return when (Prefs.mediaViewMode) {
            0, 2 -> 1
            4 -> 2
            else -> 3
        }
    }

    private fun gridSpanForFiles(): Int {
        if (!isGridCategory()) return 1
        return when (Prefs.mediaViewMode) {
            0, 2 -> 1
            else -> Prefs.mediaGridSpan
        }
    }

    private val fastScrollLabelProvider: (Int) -> String = { pos ->
        if (isShowingFolderList()) {
            val b = filteredBuckets.getOrNull(pos)
            if (b == null) ""
            else {
                val ym = Util.formatYearMonth(b.latestMtime)
                val head = if (ym.isNotEmpty()) "$ym (${b.name})" else b.name
                "$head\n${pos + 1} / ${filteredBuckets.size}"
            }
        } else {
            val entry = displayEntries.getOrNull(pos)
            when (entry) {
                null -> ""
                is GridEntry.DateTile -> "${entry.ym}/${entry.day}\n${pos + 1} / ${displayEntries.size}"
                is GridEntry.MediaItem -> {
                    val r = entry.row
                    val top = when (Prefs.mediaSortKey) {
                        0 -> r.name.take(1).uppercase()
                        1 -> Util.formatSize(r.size)
                        else -> Util.formatYearMonth(r.mtime)
                    }
                    if (top.isNotEmpty()) "$top\n${pos + 1} / ${displayEntries.size}" else "${pos + 1} / ${displayEntries.size}"
                }
            }
        }
    }

    private val gles3Supported: Boolean by lazy {
        val am = getSystemService(ACTIVITY_SERVICE) as? android.app.ActivityManager
        if ((am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0) < 0x30000) return@lazy false
        probeGles3Context()
    }

    private fun probeGles3Context(): Boolean {
        val egl = javax.microedition.khronos.egl.EGLContext.getEGL() as? javax.microedition.khronos.egl.EGL10
            ?: return false
        val dpy = egl.eglGetDisplay(javax.microedition.khronos.egl.EGL10.EGL_DEFAULT_DISPLAY)
        if (dpy === javax.microedition.khronos.egl.EGL10.EGL_NO_DISPLAY) return false
        val ver = IntArray(2)
        if (!egl.eglInitialize(dpy, ver)) return false
        return try {
            val cfgAttr = intArrayOf(
                javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                javax.microedition.khronos.egl.EGL10.EGL_SURFACE_TYPE, javax.microedition.khronos.egl.EGL10.EGL_WINDOW_BIT,
                javax.microedition.khronos.egl.EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<javax.microedition.khronos.egl.EGLConfig>(1)
            val num = IntArray(1)
            if (!egl.eglChooseConfig(dpy, cfgAttr, configs, 1, num) || num[0] <= 0 || configs[0] == null) {
                return false
            }
            val ctxAttr = intArrayOf(0x3098, 3, javax.microedition.khronos.egl.EGL10.EGL_NONE)
            val ctx = egl.eglCreateContext(dpy, configs[0], javax.microedition.khronos.egl.EGL10.EGL_NO_CONTEXT, ctxAttr)
            val ok = ctx != null && ctx !== javax.microedition.khronos.egl.EGL10.EGL_NO_CONTEXT
            if (ok) egl.eglDestroyContext(dpy, ctx)
            ok
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensureGlGrid(): GlMediaGridView {
        glGrid?.let { return it }
        val view = glGridStub.inflate() as GlMediaGridView
        view.onItemClick = { row -> onClickRow(row) }
        view.onItemLongClick = { row -> startSelection(row) }
        view.onPinchSpanDelta = { delta -> changeGridSpan(delta) }
        view.onScrollChanged = {
            if (useGlGrid()) fastScroller.onExternalScrollChanged()
        }
        view.onGlInitFailed = {
            if (!glFallback) {
                glFallback = true
                reload()
            }
        }
        glGrid = view
        return view
    }

    private fun hideGlGrid() {
        glGrid?.let { g ->
            if (g.visibility == View.VISIBLE) g.onPause()
            g.visibility = View.GONE
        }
    }

    private fun currentScrollIndex(): Int = when {
        useGlGrid() -> glGrid?.firstVisibleItemIndex() ?: 0
        useVirtualGrid() -> virtualGrid.firstVisibleItemIndex()
        else -> (recycler.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("show_folders", showFolders)
        outState.putString("query", query)
        outState.putString("bucket_id", currentBucket?.bucketId)
        outState.putInt("scroll_pos", currentScrollIndex())
    }

    private fun useGlGrid(): Boolean =
        !isShowingFolderList() && isGridCategory() && gridSpanForFiles() >= 5 && !Prefs.showDateHeaders && gles3Supported && !glFallback

    private fun useVirtualGrid(): Boolean =
        !isShowingFolderList() && isGridCategory() && gridSpanForFiles() >= 2 && !useGlGrid()

    private fun changeGridSpan(stepDelta: Int) {
        val curSpan = Prefs.mediaGridSpan
        var idx = spanSteps.indexOfFirst { it >= curSpan }
        if (idx < 0) idx = spanSteps.size - 1
        val nextIdx = (idx + stepDelta).coerceIn(0, spanSteps.size - 1)
        val newSpan = spanSteps[nextIdx]
        if (newSpan == curSpan) return

        val firstPos = currentScrollIndex()
        Prefs.mediaGridSpan = newSpan
        applyRenderMode(firstPos)
    }

    private fun applyRenderMode(scrollToPos: Int = -1) {
        if (isShowingFolderList()) {
            virtualGrid.visibility = View.GONE
            hideGlGrid()
            recycler.visibility = View.VISIBLE
            fastScroller.attach(recycler, fastScrollLabelProvider)
            val span = gridSpanForFolders()
            recycler.layoutManager = if (span > 1) GridLayoutManager(this, span) else LinearLayoutManager(this)
            recycler.adapter = folderAdapter
            return
        }
        val span = gridSpanForFiles()
        when {
            useGlGrid() -> {
                recycler.visibility = View.GONE
                virtualGrid.visibility = View.GONE
                val g = ensureGlGrid()
                g.visibility = View.VISIBLE
                g.onResume()
                fastScroller.attach(g, fastScrollLabelProvider)
                g.setData(ArrayList(displayEntries), mode, span, selected.keys.toSet())
                if (scrollToPos >= 0) g.post { g.scrollToItemIndex(scrollToPos) }
            }
            useVirtualGrid() -> {
                recycler.visibility = View.GONE
                hideGlGrid()
                virtualGrid.visibility = View.VISIBLE
                fastScroller.attach(virtualGrid, fastScrollLabelProvider)
                virtualGrid.setData(
                    ArrayList(displayEntries),
                    mode,
                    span,
                    selected.keys.toSet(),
                    !Prefs.hideFileName && span < 5
                )
                if (scrollToPos >= 0) virtualGrid.post { virtualGrid.scrollToItemIndex(scrollToPos) }
            }
            else -> {
                virtualGrid.visibility = View.GONE
                hideGlGrid()
                recycler.visibility = View.VISIBLE
                fastScroller.attach(recycler, fastScrollLabelProvider)
                val lm = recycler.layoutManager as? GridLayoutManager
                if (lm != null && recycler.adapter === mediaAdapter && lm.spanCount == span) {
                    mediaAdapter.notifyDataSetChanged()
                } else {
                    recycler.layoutManager = if (span > 1) GridLayoutManager(this, span) else LinearLayoutManager(this)
                    recycler.adapter = mediaAdapter
                    mediaAdapter.submit(ArrayList(displayEntries))
                }
                if (scrollToPos >= 0) {
                    (recycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(scrollToPos, 0)
                }
                prefetchVisibleRange()
            }
        }
    }

    private fun isGridCategory(): Boolean = mode == M_IMAGES || mode == M_VIDEOS

    override fun onResume() {
        super.onResume()
        updatePasteBar()
        glGrid?.let { g ->
            if (g.visibility == View.VISIBLE) g.onResume()
        }
    }

    override fun onPause() {
        super.onPause()
        ThumbEngine.resetScrollingState()
        glGrid?.let { g ->
            if (g.visibility == View.VISIBLE) g.onPause()
        }
        FmCore.thumbFlush()
    }

    override fun onDestroy() {
        super.onDestroy()
        queryCancelSignal?.cancel()
        ThumbEngine.resetScrollingState()
        ThumbEngine.cancelWarmup()
    }

    private fun thumbTargetSize(): Int {
        val span = gridSpanForFiles()
        return when {
            span >= 8 -> 72
            span >= 5 -> 112
            else -> 192
        }
    }

    private fun refreshVisibleAndPrefetch(forceDiskDecode: Boolean = false) {
        val tSize = if (isShowingFolderList()) 192 else thumbTargetSize()
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i)
            val vh = recycler.getChildViewHolder(child)
            val pos = vh.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) continue
            when (vh) {
                is MediaGridVH -> {
                    val item = displayEntries.getOrNull(pos) as? GridEntry.MediaItem ?: continue
                    val row = item.row
                    val key = ThumbEngine.mediaKey(mode, row.id, row.path, row.name)
                    vh.thumb.tag = key
                    val uri = if (row.id >= 0) uriFor(row) else null
                    ThumbEngine.load(this, key, mode, vh.thumb, uri, row.path, tSize, forceDiskDecode)
                }
                is MediaListVH -> {
                    if (!isGridCategory()) continue
                    val item = displayEntries.getOrNull(pos) as? GridEntry.MediaItem ?: continue
                    val row = item.row
                    val key = ThumbEngine.mediaKey(mode, row.id, row.path, row.name)
                    vh.icon.tag = key
                    val uri = if (row.id >= 0) uriFor(row) else null
                    ThumbEngine.load(this, key, mode, vh.icon, uri, row.path, 112, forceDiskDecode)
                }
                is FolderGridVH -> {
                    val b = filteredBuckets.getOrNull(pos) ?: continue
                    val key = "b:$mode:${b.bucketId}:${b.latestId}"
                    vh.thumb.tag = key
                    val uri = if (b.latestId >= 0) Media.uriFor(b.latestId, mode) else null
                    ThumbEngine.load(this, key, mode, vh.thumb, uri, b.samplePath, 192, forceDiskDecode)
                }
            }
        }
        prefetchVisibleRange()
    }

    private fun prefetchVisibleRange() {
        if (!isGridCategory() && !isShowingFolderList()) return
        val lm = recycler.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last < first) return
        val out = ArrayList<ThumbPrefetchItem>()
        if (isShowingFolderList()) {
            val from = (first - 8).coerceAtLeast(0)
            val to = (last + 16).coerceAtMost(filteredBuckets.size - 1)
            for (i in from..to) {
                val b = filteredBuckets[i]
                val key = "b:$mode:${b.bucketId}:${b.latestId}"
                val uri = if (b.latestId >= 0) Media.uriFor(b.latestId, mode) else null
                out.add(ThumbPrefetchItem(key, mode, uri, b.samplePath, 192))
            }
        } else {
            val tSize = thumbTargetSize()
            val from = (first - 24).coerceAtLeast(0)
            val to = (last + 24).coerceAtMost(displayEntries.size - 1)
            for (i in from..to) {
                val item = displayEntries[i] as? GridEntry.MediaItem ?: continue
                val r = item.row
                val key = ThumbEngine.mediaKey(mode, r.id, r.path, r.name)
                val uri = if (r.id >= 0) Media.uriFor(r.id, mode) else null
                out.add(ThumbPrefetchItem(key, mode, uri, r.path, tSize))
            }
        }
        ThumbEngine.prefetch(this, out)
    }

    private fun reload() {
        loadGen.incrementAndGet()
        queryCancelSignal?.cancel()
        loadJob?.cancel()
        actionMode?.finish()
        ThumbEngine.cancelWarmup()
        ThumbEngine.clearPending()
        updateHeader()
        updatePasteBar()
        emptyBox.visibility = View.GONE
        applyRenderMode()
        if (isShowingFolderList()) {
            fetchFolders()
        } else {
            fetchAllMedia()
        }
    }

    private fun sortBuckets(list: MutableList<MediaBucket>) {
        val asc = Prefs.mediaSortAsc
        val cmp: Comparator<MediaBucket> = when (Prefs.mediaSortKey) {
            0 -> compareBy { it.name.lowercase() }
            1 -> compareBy { it.totalBytes }
            else -> compareBy { it.latestMtime }
        }
        list.sortWith(if (asc) cmp else cmp.reversed())
    }

    private fun sortRows(list: MutableList<MediaRow>) {
        val asc = Prefs.mediaSortAsc
        val cmp: Comparator<MediaRow> = when (Prefs.mediaSortKey) {
            0 -> compareBy { it.name.lowercase() }
            1 -> compareBy { it.size }
            3 -> compareBy<MediaRow> { File(it.name).extension.lowercase() }.thenBy { it.name.lowercase() }
            else -> compareBy { it.mtime }
        }
        list.sortWith(if (asc) cmp else cmp.reversed())
    }

    private fun applyFilter() {
        if (isShowingFolderList()) {
            filteredBuckets.clear()
            if (query.isEmpty()) filteredBuckets.addAll(allBuckets)
            else filteredBuckets.addAll(allBuckets.filter { it.name.contains(query, true) })
            sortBuckets(filteredBuckets)
            folderAdapter.notifyDataSetChanged()
            showEmpty(filteredBuckets.isEmpty())
        } else {
            filteredRows.clear()
            if (query.isEmpty()) filteredRows.addAll(allRows)
            else filteredRows.addAll(allRows.filter { it.name.contains(query, true) })
            if (currentBucket?.isFallbackDir == true) sortRows(filteredRows)
            buildDisplayEntries()
            val span = gridSpanForFiles()
            val restorePos = if (pendingRestorePos > 0) pendingRestorePos.also { pendingRestorePos = 0 } else -1
            when {
                useGlGrid() -> {
                    val g = ensureGlGrid()
                    g.setData(ArrayList(displayEntries), mode, span, selected.keys.toSet())
                    if (restorePos > 0) g.post { g.scrollToItemIndex(restorePos) }
                }
                useVirtualGrid() -> {
                    virtualGrid.setData(
                        ArrayList(displayEntries),
                        mode,
                        span,
                        selected.keys.toSet(),
                        !Prefs.hideFileName && span < 5
                    )
                    if (restorePos > 0) virtualGrid.post { virtualGrid.scrollToItemIndex(restorePos) }
                }
                else -> {
                    mediaAdapter.submit(ArrayList(displayEntries))
                    if (restorePos > 0) (recycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(restorePos, 0)
                }
            }
            showEmpty(filteredRows.isEmpty())
        }
    }

    private val dateDayKeyFmt = DateTimeFormatter.ofPattern("yyyy/MM/dd", Locale.US)
    private val dateYmFmt = DateTimeFormatter.ofPattern("yyyy/MM", Locale.US)
    private val dateDayFmt = DateTimeFormatter.ofPattern("dd", Locale.US)
    private val dateDowFmt = DateTimeFormatter.ofPattern("EEE", Locale.US)

    private fun buildDisplayEntries() {
        displayEntries.clear()
        val showDates = Prefs.showDateHeaders && gridSpanForFiles() > 1 && isGridCategory()
        if (!showDates) {
            for (r in filteredRows) displayEntries.add(GridEntry.MediaItem(r))
            return
        }
        val zone = ZoneId.systemDefault()
        var lastDay = ""
        for (r in filteredRows) {
            if (r.mtime > 0L) {
                val zdt = Instant.ofEpochMilli(r.mtime).atZone(zone)
                val dayKey = dateDayKeyFmt.format(zdt)
                if (dayKey != lastDay) {
                    lastDay = dayKey
                    displayEntries.add(
                        GridEntry.DateTile(
                            dateYmFmt.format(zdt),
                            dateDayFmt.format(zdt),
                            dateDowFmt.format(zdt),
                            r.mtime
                        )
                    )
                }
            }
            displayEntries.add(GridEntry.MediaItem(r))
        }
    }

    private fun showEmpty(empty: Boolean) {
        if (empty) {
            emptyBox.visibility = View.VISIBLE
            val needPerm = !hasMediaPermission()
            btnGrantPerm.visibility = if (needPerm) View.VISIBLE else View.GONE
            emptyView.text = if (needPerm) getString(R.string.permission_required) else getString(R.string.empty_items)
        } else {
            emptyBox.visibility = View.GONE
        }
    }

    private fun fetchFolders() {
        loadJob?.cancel()
        val myGen = loadGen.get()
        val key = MediaCache.bucketsKey(mode, Prefs.showHidden)
        val cached = MediaCache.buckets[key]
        if (cached != null) {
            loadingView.visibility = View.GONE
            allBuckets.clear()
            allBuckets.addAll(cached)
            applyFilter()
            updateHeader()
            pendingRestoreBucketId?.let { bid ->
                pendingRestoreBucketId = null
                cached.firstOrNull { it.bucketId == bid }?.let { b ->
                    currentBucket = b
                    reload()
                    return
                }
            }
        } else {
            loadingView.visibility = View.VISIBLE
        }
        loadJob = lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                Media.queryBuckets(this@MediaBrowserActivity, baseUri(), mode, Prefs.showHidden)
            }
            if (myGen != loadGen.get()) return@launch
            MediaCache.buckets[key] = res
            loadingView.visibility = View.GONE
            if (cached == null || res != allBuckets) {
                allBuckets.clear()
                allBuckets.addAll(res)
                applyFilter()
                updateHeader()
                pendingRestoreBucketId?.let { bid ->
                    pendingRestoreBucketId = null
                    res.firstOrNull { it.bucketId == bid }?.let { b ->
                        currentBucket = b
                        reload()
                        return@launch
                    }
                }
            }
        }
    }

    private fun fetchAllMedia() {
        loadJob?.cancel()
        val myGen = loadGen.get()
        val cancelSig = android.os.CancellationSignal().also { queryCancelSignal = it }
        val b = currentBucket
        val key = MediaCache.rowsKey(
            mode,
            b?.bucketId,
            b?.isFallbackDir == true,
            Prefs.showHidden,
            Prefs.mediaSortKey,
            Prefs.mediaSortAsc
        )
        val cached = MediaCache.rows[key]
        if (cached != null) {
            loadingView.visibility = View.GONE
            allRows.clear()
            allRows.addAll(cached)
            applyFilter()
            recycler.post { prefetchVisibleRange() }
        } else {
            allRows.clear()
            filteredRows.clear()
            displayEntries.clear()
            mediaAdapter.submit(emptyList())
            virtualGrid.setData(emptyList(), mode, gridSpanForFiles(), emptySet(), false)
            glGrid?.setData(emptyList(), mode, gridSpanForFiles(), emptySet())
            loadingView.visibility = View.VISIBLE
        }
        loadJob = lifecycleScope.launch {
            val batch = withContext(Dispatchers.IO) {
                if (b != null && b.isFallbackDir) {
                    Media.queryFallbackFiles(b.bucketId, mode, Prefs.showHidden)
                } else {
                    val ms = if (cached == null && mode != M_RECENT) {
                        queryAllRowsStreaming(cancelSig) { firstChunk ->
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && myGen == loadGen.get() && allRows.isEmpty()) {
                                    loadingView.visibility = View.GONE
                                    allRows.addAll(firstChunk)
                                    applyFilter()
                                }
                            }
                        }
                    } else {
                        queryAllRows()
                    }
                    if (ms.isEmpty() && b?.samplePath != null && Media.hasAllAccess(this@MediaBrowserActivity)) {
                        val parent = File(b.samplePath).parentFile
                        if (parent != null && parent.isDirectory) {
                            Media.queryFallbackFiles(parent.absolutePath, mode, Prefs.showHidden)
                        } else ms
                    } else ms
                }
            }
            if (myGen != loadGen.get() || cancelSig.isCanceled) return@launch
            MediaCache.rows[key] = batch
            loadingView.visibility = View.GONE
            if (cached == null || batch != allRows) {
                allRows.clear()
                if (batch.isNotEmpty()) {
                    allRows.addAll(batch)
                }
                applyFilter()
                recycler.post { prefetchVisibleRange() }
            }
            if (mode == M_IMAGES && allRows.isNotEmpty()) {
                val warmItems = allRows.mapNotNull { r ->
                    val p = r.path
                    if (p != null) ThumbEngine.thumbKey(mode, r) to p else null
                }
                if (warmItems.isNotEmpty()) ThumbEngine.startWarmup(warmItems)
            }
        }
    }

    private fun baseUri(): Uri = when (mode) {
        M_IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        M_VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        M_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Files.getContentUri("external")
    }

    private fun sortColumn(): String = when (Prefs.mediaSortKey) {
        0 -> MediaStore.MediaColumns.DISPLAY_NAME
        1 -> MediaStore.MediaColumns.SIZE
        3 -> MediaStore.MediaColumns.MIME_TYPE
        else -> when (mode) {
            M_IMAGES, M_VIDEOS, M_AUDIO -> MediaStore.MediaColumns.DATE_MODIFIED
            else -> MediaStore.Files.FileColumns.DATE_MODIFIED
        }
    }

    private fun queryAllRows(): List<MediaRow> {
        val uri = baseUri()
        var sel: String? = null
        var args: Array<String>? = null
        val b = currentBucket
        if (b != null) {
            sel = "${MediaStore.MediaColumns.BUCKET_ID} = ?"
            args = arrayOf(b.bucketId)
        } else if (mode == M_DOCS) {
            val d = Media.docSelection()
            sel = d.first
            args = d.second
        }
        val limit = if (mode == M_RECENT) 2000 else 0
        return Media.queryAll(this, uri, sel, args, sortColumn(), !Prefs.mediaSortAsc, limit)
    }

    private fun queryAllRowsStreaming(
        cancelSignal: android.os.CancellationSignal,
        onFirstChunk: (List<MediaRow>) -> Unit
    ): List<MediaRow> {
        val uri = baseUri()
        var sel: String? = null
        var args: Array<String>? = null
        val b = currentBucket
        if (b != null) {
            sel = "${MediaStore.MediaColumns.BUCKET_ID} = ?"
            args = arrayOf(b.bucketId)
        } else if (mode == M_DOCS) {
            val d = Media.docSelection()
            sel = d.first
            args = d.second
        }
        return Media.queryAllStreaming(this, uri, sel, args, sortColumn(), !Prefs.mediaSortAsc, 240, cancelSignal, onFirstChunk)
    }

    private fun showViewOptionsDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_view_options, null)
        val cbApplyAll = v.findViewById<CheckBox>(R.id.cbApplyAll)
        val rgView = v.findViewById<RadioGroup>(R.id.rgView)
        val cbHideName = v.findViewById<CheckBox>(R.id.cbHideName)
        val rowSort = v.findViewById<View>(R.id.rowSort)
        val tvSortValue = v.findViewById<TextView>(R.id.tvSortValue)
        val cbShowHidden = v.findViewById<CheckBox>(R.id.cbShowHidden)
        val cbShowDateHeaders = v.findViewById<CheckBox>(R.id.cbShowDateHeaders)

        cbApplyAll.isChecked = Prefs.applyAllFolders
        cbHideName.isChecked = Prefs.hideFileName
        cbShowHidden.isChecked = Prefs.showHidden
        cbShowDateHeaders.isChecked = Prefs.showDateHeaders

        val checkedId = when (Prefs.mediaViewMode) {
            0 -> R.id.rbList
            2 -> R.id.rbCompact
            3 -> R.id.rbGrid3
            4 -> R.id.rbGrid2
            else -> R.id.rbGrid4
        }
        rgView.check(checkedId)

        var tempSortKey = Prefs.mediaSortKey
        var tempSortAsc = Prefs.mediaSortAsc
        fun refreshSortLabel() {
            val label = when (tempSortKey) {
                0 -> "名前"
                1 -> "サイズ"
                3 -> "種類"
                else -> "日付"
            }
            val arrow = if (tempSortAsc) "▲" else "▼"
            tvSortValue.text = "$label $arrow"
        }
        refreshSortLabel()

        rowSort.setOnClickListener {
            val keys = arrayOf("名前", "サイズ", "日付", "種類")
            AlertDialog.Builder(this)
                .setTitle("並び替え")
                .setItems(keys) { _, k ->
                    tempSortKey = k
                    AlertDialog.Builder(this)
                        .setTitle("順序")
                        .setItems(arrayOf("昇順 ▲", "降順 ▼")) { _, dir ->
                            tempSortAsc = dir == 0
                            refreshSortLabel()
                        }
                        .show()
                }
                .show()
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.view_options)
            .setView(v)
            .setPositiveButton(R.string.ok) { _, _ ->
                Prefs.applyAllFolders = cbApplyAll.isChecked
                Prefs.mediaViewMode = when (rgView.checkedRadioButtonId) {
                    R.id.rbList -> 0
                    R.id.rbCompact -> 2
                    R.id.rbGrid3 -> {
                        Prefs.mediaGridSpan = 3
                        3
                    }
                    R.id.rbGrid2 -> {
                        Prefs.mediaGridSpan = 2
                        4
                    }
                    else -> {
                        Prefs.mediaGridSpan = 4
                        1
                    }
                }
                Prefs.hideFileName = cbHideName.isChecked
                Prefs.mediaSortKey = tempSortKey
                Prefs.mediaSortAsc = tempSortAsc
                Prefs.showHidden = cbShowHidden.isChecked
                Prefs.showDateHeaders = cbShowDateHeaders.isChecked
                reload()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun uriFor(row: MediaRow): Uri {
        if (row.id >= 0) return Media.uriFor(row.id, mode)
        val p = row.path ?: return Uri.EMPTY
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", File(p))
    }

    private fun rowKey(row: MediaRow): String = row.selectionKey

    private fun onClickRow(row: MediaRow) {
        if (actionMode != null) {
            val k = rowKey(row)
            if (selected.containsKey(k)) selected.remove(k) else selected[k] = row
            if (selected.isEmpty()) {
                actionMode?.finish()
            } else {
                updateSelectionUi()
                mediaAdapter.notifyDataSetChanged()
            }
            return
        }
        openRow(row)
    }

    private fun startSelection(row: MediaRow) {
        if (actionMode == null) actionMode = startSupportActionMode(actionCb)
        selected[rowKey(row)] = row
        updateSelectionUi()
        mediaAdapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        actionMode?.title = "${selected.size}/${filteredRows.size}"
        selectionBar.visibility = View.VISIBLE
        pasteBar.visibility = View.GONE
        val single = selected.size == 1
        btnActRename.isEnabled = single
        btnActRename.alpha = if (single) 1f else 0.4f
        val keys = selected.keys.toSet()
        virtualGrid.setSelectedKeys(keys)
        glGrid?.setSelectedKeys(keys)
    }

    private fun updatePasteBar() {
        val show = FileClipboard.hasItems() && actionMode == null && !isShowingFolderList()
        pasteBar.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun selectedFiles(): List<File> =
        selected.values.mapNotNull { r -> r.path?.let { File(it) }?.takeIf { it.exists() } }

    private fun copyOrMoveSelection(move: Boolean) {
        val files = selectedFiles()
        if (files.isEmpty()) {
            Util.toast(this, "対象ファイルが見つかりません")
            return
        }
        FileClipboard.set(files, move)
        actionMode?.finish()
        updatePasteBar()
        Util.toast(this, if (move) "${files.size}件を切り取りました。貼り付け先で「貼り付け」を押してください" else "${files.size}件をコピーしました。貼り付け先で「貼り付け」を押してください")
    }

    private fun confirmDeleteSelected() {
        val items = selected.values.toList()
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_delete)
            .setMessage("${items.size}件を削除しますか？")
            .setPositiveButton(R.string.ok) { _, _ ->
                actionMode?.finish()
                deleteRows(items)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renameSelected(row: MediaRow) {
        val path = row.path
        if (path == null) {
            Util.toast(this, "このファイルは名前変更できません")
            return
        }
        val file = File(path)
        val input = android.widget.EditText(this)
        input.setText(file.name)
        input.setSelection(file.name.length)
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty() || newName == "." || newName == ".." || newName.contains('/') || newName.contains('\\')) {
                    Util.toast(this, "使用できないファイル名です")
                } else if (newName != file.name) {
                    val target = File(file.parentFile, newName)
                    if (target.exists()) {
                        Util.toast(this, "同名のファイルが存在します")
                    } else if (FmCore.rename(file.absolutePath, target.absolutePath)) {
                        actionMode?.finish()
                        lifecycleScope.launch {
                            scanAndWait(arrayOf(file.absolutePath, target.absolutePath))
                            MediaCache.invalidateAll()
                            reload()
                        }
                    } else {
                        Util.toast(this, "名前変更に失敗")
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showMoreSelectionDialog() {
        val items = selected.values.toList()
        if (items.isEmpty()) return
        val opts = if (items.size == 1) arrayOf(getString(R.string.share), getString(R.string.info)) else arrayOf(getString(R.string.share))
        AlertDialog.Builder(this)
            .setTitle(R.string.more)
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> {
                        if (items.size == 1) shareRow(items.first()) else shareRows(items)
                        actionMode?.finish()
                    }
                    1 -> {
                        val r = items.first()
                        val msg = buildString {
                            append("名前: ").append(r.name).append('\n')
                            r.path?.let { append("パス: ").append(it).append('\n') }
                            append("サイズ: ").append(Util.formatSize(r.size)).append('\n')
                            append("更新: ").append(Util.formatTime(r.mtime))
                        }
                        AlertDialog.Builder(this).setTitle(R.string.info).setMessage(msg).setPositiveButton(R.string.ok, null).show()
                    }
                }
            }
            .show()
    }

    private fun currentDirForPaste(): File? {
        val b = currentBucket ?: return null
        if (b.isFallbackDir) return File(b.bucketId)
        val sample = b.samplePath ?: allRows.firstOrNull()?.path
        return sample?.let { File(it).parentFile }
    }

    private suspend fun scanAndWait(paths: Array<String>) {
        if (paths.isEmpty()) return
        val pending = kotlinx.coroutines.CompletableDeferred<Unit>()
        val rem = java.util.concurrent.atomic.AtomicInteger(paths.size)
        MediaScannerConnection.scanFile(this, paths, null) { _, _ ->
            if (rem.decrementAndGet() <= 0) pending.complete(Unit)
        }
        kotlinx.coroutines.withTimeoutOrNull(800L) { pending.await() }
    }

    private fun executePaste() {
        val dstDir = currentDirForPaste()
        if (dstDir == null || !dstDir.isDirectory) {
            Util.toast(this, "貼り付け先のフォルダを開いてください")
            return
        }
        val files = FileClipboard.files.toList()
        if (files.isEmpty()) {
            FileClipboard.clear()
            updatePasteBar()
            return
        }
        val move = FileClipboard.isMove
        val hasConflicts = files.any { File(dstDir, it.name).exists() }
        if (hasConflicts) {
            val opts = arrayOf("自動連番して残す (推奨)", "上書きする", "同名ファイルをスキップ")
            AlertDialog.Builder(this)
                .setTitle("同名ファイルが存在します")
                .setItems(opts) { _, which ->
                    runPasteWithMode(dstDir, files, move, which)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            runPasteWithMode(dstDir, files, move, 0)
        }
    }

    private fun runPasteWithMode(dstDir: File, files: List<File>, move: Boolean, conflictMode: Int) {
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        val pb = view.findViewById<ProgressBar>(R.id.pb)
        val tv = view.findViewById<TextView>(R.id.tv)
        pb.isIndeterminate = true
        tv.text = "${files.size}件処理中..."
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (move) R.string.move else R.string.copy)
            .setView(view)
            .setCancelable(false)
            .create()
        dlg.show()
        lifecycleScope.launch {
            val ok = if (move) FileOps.moveWithMode(files, dstDir, conflictMode) else FileOps.copyWithMode(files, dstDir, conflictMode)
            val scanPaths = ArrayList<String>()
            files.forEach { src ->
                scanPaths.add(src.absolutePath)
                scanPaths.add(File(dstDir, src.name).absolutePath)
            }
            scanAndWait(scanPaths.toTypedArray())
            DirCache.clear()
            MediaCache.invalidateAll()
            FileClipboard.clear()
            dlg.dismiss()
            updatePasteBar()
            Util.toast(this@MediaBrowserActivity, if (ok) "貼り付けました" else "一部のファイルでエラー")
            reload()
        }
    }

    private val actionCb = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0, 1, 0, R.string.select_all)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId == 1) {
                selected.clear()
                filteredRows.forEach { selected[rowKey(it)] = it }
                updateSelectionUi()
                mediaAdapter.notifyDataSetChanged()
                return true
            }
            return false
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            selected.clear()
            selectionBar.visibility = View.GONE
            updatePasteBar()
            virtualGrid.setSelectedKeys(emptySet())
            glGrid?.setSelectedKeys(emptySet())
            mediaAdapter.notifyDataSetChanged()
        }
    }

    private fun openRow(row: MediaRow) {
        if (mode == M_IMAGES) {
            ViewerSession.items.clear()
            filteredRows.forEach {
                val u = if (it.id >= 0) Media.uriFor(it.id, mode) else null
                ViewerSession.items.add(ViewerItem(it.id, it.name, it.path, u, it.size, it.mtime, it.mime))
            }
            ViewerSession.startIndex = filteredRows.indexOfFirst { rowKey(it) == rowKey(row) }.coerceAtLeast(0)
            viewerLauncher.launch(Intent(this, ImageViewerActivity::class.java))
            return
        }
        try {
            Util.openUri(this, uriFor(row), row.mime ?: Util.mimeFor(File(row.name)))
        } catch (_: Throwable) {
            Util.toast(this, "開けません")
        }
    }

    private fun shareRow(row: MediaRow) {
        try {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = row.mime ?: Util.mimeFor(File(row.name))
                putExtra(Intent.EXTRA_STREAM, uriFor(row))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, null))
        } catch (_: Throwable) {
            Util.toast(this, "共有できません")
        }
    }

    private fun shareRows(items: List<MediaRow>) {
        try {
            val uris = ArrayList<Uri>(items.map { uriFor(it) })
            val i = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, null))
        } catch (_: Throwable) {
            Util.toast(this, "共有できません")
        }
    }

    private fun deleteRows(items: List<MediaRow>) {
        lifecycleScope.launch {
            var count = 0
            val pendingApproveUris = ArrayList<Uri>()
            withContext(Dispatchers.IO) {
                for (row in items) {
                    try {
                        val ok = if (row.id >= 0) {
                            val u = uriFor(row)
                            val deleted = contentResolver.delete(u, null, null) > 0
                            if (!deleted) pendingApproveUris.add(u)
                            deleted
                        } else {
                            row.path?.let { File(it).delete() } ?: false
                        }
                        if (ok) count++
                    } catch (_: android.app.RecoverableSecurityException) {
                        if (row.id >= 0) pendingApproveUris.add(uriFor(row))
                    } catch (_: Throwable) {
                    }
                }
            }
            if (count > 0) {
                Util.toast(this@MediaBrowserActivity, "${count}件削除しました")
                MediaCache.invalidateAll()
                reload()
            }
            if (pendingApproveUris.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val pi = MediaStore.createDeleteRequest(contentResolver, pendingApproveUris)
                    deleteReqLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
                } catch (_: Throwable) {
                    if (count == 0) Util.toast(this@MediaBrowserActivity, "削除権限がありません")
                }
            } else if (count == 0) {
                Util.toast(this@MediaBrowserActivity, "0件削除しました")
            }
        }
    }

    private class FolderGridVH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val name: TextView = v.findViewById(R.id.name)
    }

    private class MediaGridVH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val name: TextView = v.findViewById(R.id.name)
        val check: View = v.findViewById(R.id.check)
    }

    private class MediaListVH(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.icon)
        val name: TextView = v.findViewById(R.id.name)
        val sub: TextView = v.findViewById(R.id.sub)
        val check: View = v.findViewById(R.id.check)
    }

    private class DateTileVH(v: View) : RecyclerView.ViewHolder(v) {
        val tvYm: TextView = v.findViewById(R.id.tvDateYm)
        val tvDay: TextView = v.findViewById(R.id.tvDateDay)
        val tvDow: TextView = v.findViewById(R.id.tvDateDow)
    }

    private inner class FolderAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (gridSpanForFolders() > 1) 1 else 0

        override fun getItemCount() = filteredBuckets.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = android.view.LayoutInflater.from(parent.context)
            return if (viewType == 1) {
                FolderGridVH(inf.inflate(R.layout.item_media_folder, parent, false))
            } else {
                MediaListVH(inf.inflate(R.layout.item_file, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val b = filteredBuckets[position]
            when (holder) {
                is FolderGridVH -> {
                    holder.name.text = "${b.name} (${b.count})"
                    val key = "b:$mode:${b.bucketId}:${b.latestId}"
                    holder.thumb.tag = key
                    val uri = if (b.latestId >= 0) Media.uriFor(b.latestId, mode) else null
                    ThumbEngine.load(this@MediaBrowserActivity, key, mode, holder.thumb, uri, b.samplePath, 192)
                }
                is MediaListVH -> {
                    holder.check.visibility = View.GONE
                    holder.icon.setImageResource(R.drawable.ic_folder)
                    holder.name.text = "${b.name} (${b.count})"
                    holder.sub.text = Util.formatSize(b.totalBytes)
                }
            }
            holder.itemView.setOnClickListener {
                currentBucket = b
                query = ""
                reload()
            }
        }
    }

    private inner class MediaAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var data: List<GridEntry> = emptyList()

        fun submit(l: List<GridEntry>) {
            data = l
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int {
            return when (data[position]) {
                is GridEntry.DateTile -> 2
                is GridEntry.MediaItem -> if (gridSpanForFiles() > 1) 1 else 0
            }
        }

        override fun getItemCount() = data.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = android.view.LayoutInflater.from(parent.context)
            return when (viewType) {
                2 -> DateTileVH(inflater.inflate(R.layout.item_media_date, parent, false))
                1 -> MediaGridVH(inflater.inflate(R.layout.item_media_grid, parent, false)).apply {
                    itemView.setOnClickListener {
                        val pos = bindingAdapterPosition
                        val row = (data.getOrNull(pos) as? GridEntry.MediaItem)?.row ?: return@setOnClickListener
                        onClickRow(row)
                    }
                    itemView.setOnLongClickListener {
                        val pos = bindingAdapterPosition
                        val row = (data.getOrNull(pos) as? GridEntry.MediaItem)?.row ?: return@setOnLongClickListener false
                        startSelection(row)
                        true
                    }
                }
                else -> MediaListVH(inflater.inflate(R.layout.item_file, parent, false)).apply {
                    itemView.setOnClickListener {
                        val pos = bindingAdapterPosition
                        val row = (data.getOrNull(pos) as? GridEntry.MediaItem)?.row ?: return@setOnClickListener
                        onClickRow(row)
                    }
                    itemView.setOnLongClickListener {
                        val pos = bindingAdapterPosition
                        val row = (data.getOrNull(pos) as? GridEntry.MediaItem)?.row ?: return@setOnLongClickListener false
                        startSelection(row)
                        true
                    }
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val span = gridSpanForFiles()
            val tSize = thumbTargetSize()
            when (val entry = data[position]) {
                is GridEntry.DateTile -> {
                    val h = holder as DateTileVH
                    h.tvYm.text = entry.ym
                    h.tvDay.text = entry.day
                    h.tvDow.text = entry.dow
                    val compact = span >= 8
                    h.tvYm.textSize = if (compact) 7.5f else 10f
                    h.tvDay.textSize = if (compact) 12f else 18f
                    h.tvDow.textSize = if (compact) 7.5f else 10f
                }
                is GridEntry.MediaItem -> {
                    val row = entry.row
                    val isSel = selected.containsKey(rowKey(row))
                    if (holder is MediaGridVH) {
                        val showName = !Prefs.hideFileName && span < 5
                        holder.name.visibility = if (showName) View.VISIBLE else View.GONE
                        if (showName) holder.name.text = row.name
                        holder.check.visibility = if (isSel) View.VISIBLE else View.GONE
                        holder.itemView.setBackgroundColor(
                            if (isSel) ContextCompat.getColor(this@MediaBrowserActivity, R.color.select_bg) else 0
                        )
                        val key = ThumbEngine.thumbKey(mode, row)
                        holder.thumb.tag = key
                        val uri = row.cachedUri ?: (if (row.id >= 0) uriFor(row).also { row.cachedUri = it } else null)
                        ThumbEngine.load(this@MediaBrowserActivity, key, mode, holder.thumb, uri, row.path, tSize)
                    } else if (holder is MediaListVH) {
                        holder.check.visibility = if (isSel) View.VISIBLE else View.GONE
                        holder.itemView.setBackgroundColor(
                            if (isSel) ContextCompat.getColor(this@MediaBrowserActivity, R.color.select_bg) else 0
                        )
                        if (isGridCategory()) {
                            val key = ThumbEngine.thumbKey(mode, row)
                            holder.icon.tag = key
                            val uri = row.cachedUri ?: (if (row.id >= 0) uriFor(row).also { row.cachedUri = it } else null)
                            ThumbEngine.load(this@MediaBrowserActivity, key, mode, holder.icon, uri, row.path, 112)
                        } else {
                            holder.icon.setImageResource(Util.iconFor(File(row.name)))
                        }
                        holder.name.text = row.name
                        holder.sub.visibility = if (Prefs.mediaViewMode == 2) View.GONE else View.VISIBLE
                        holder.sub.text = "${Util.formatSize(row.size)} ・ ${Util.formatTime(row.mtime)}"
                    }
                }
            }
        }
    }
}
