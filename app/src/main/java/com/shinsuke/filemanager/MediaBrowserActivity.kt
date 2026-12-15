package com.shinsuke.filemanager

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.LruCache
import android.util.Size
import android.view.Menu
import android.view.MenuItem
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

class MediaBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val M_IMAGES = 0
        const val M_VIDEOS = 1
        const val M_AUDIO = 2
        const val M_DOCS = 3
        const val M_RECENT = 4
        private const val PAGE_SIZE = 200
    }

    private var mode = M_IMAGES
    private var showFolders = false
    private var currentBucket: MediaBucket? = null
    private var query = ""

    private val allBuckets = ArrayList<MediaBucket>()
    private val filteredBuckets = ArrayList<MediaBucket>()
    private val allRows = ArrayList<MediaRow>()
    private val filteredRows = ArrayList<MediaRow>()

    private val selected = LinkedHashMap<String, MediaRow>()
    private var actionMode: ActionMode? = null

    private lateinit var recycler: RecyclerView
    private lateinit var loadingView: ProgressBar
    private lateinit var emptyBox: View
    private lateinit var emptyView: TextView
    private lateinit var btnGrantPerm: Button
    private lateinit var tvSep2: View
    private lateinit var tvFolder: TextView
    private lateinit var spacer: View
    private lateinit var btnUp: View

    private lateinit var folderAdapter: FolderAdapter
    private lateinit var mediaAdapter: MediaAdapter

    private var loading = false
    private var hasMore = true
    private var offset = 0

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_media)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)

        mode = intent.getIntExtra(EXTRA_MODE, M_IMAGES)
        showFolders = supportsFolders()

        recycler = findViewById(R.id.list)
        loadingView = findViewById(R.id.loading)
        emptyBox = findViewById(R.id.emptyBox)
        emptyView = findViewById(R.id.empty)
        btnGrantPerm = findViewById(R.id.btnGrantPerm)
        tvSep2 = findViewById(R.id.tvSep2)
        tvFolder = findViewById(R.id.tvFolder)
        spacer = findViewById(R.id.spacer)
        btnUp = findViewById(R.id.btnUp)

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

        findViewById<FastScrollerView>(R.id.fastScroller).attach(recycler) { pos ->
            if (isShowingFolderList()) {
                val b = filteredBuckets.getOrNull(pos) ?: return@attach ""
                val ym = Util.formatYearMonth(b.latestMtime)
                val head = if (ym.isNotEmpty()) "$ym (${b.name})" else b.name
                "$head\n${pos + 1} / ${filteredBuckets.size}"
            } else {
                val r = filteredRows.getOrNull(pos) ?: return@attach ""
                val top = when (Prefs.mediaSortKey) {
                    0 -> r.name.take(1).uppercase()
                    1 -> Util.formatSize(r.size)
                    else -> Util.formatYearMonth(r.mtime)
                }
                if (top.isNotEmpty()) "$top\n${pos + 1} / ${filteredRows.size}" else "${pos + 1} / ${filteredRows.size}"
            }
        }

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isShowingFolderList() || !hasMore || loading) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                if (dy > 0 && lm.findLastVisibleItemPosition() >= mediaAdapter.itemCount - 12) {
                    fetchMediaBatch()
                }
            }
        })

        ensureMediaPermission()
        reload()
    }

    private fun hasMediaPermission(): Boolean {
        if (Media.hasAllAccess()) return true
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            when (mode) {
                M_IMAGES -> Manifest.permission.READ_MEDIA_IMAGES
                M_VIDEOS -> Manifest.permission.READ_MEDIA_VIDEO
                M_AUDIO -> Manifest.permission.READ_MEDIA_AUDIO
                else -> Manifest.permission.READ_MEDIA_IMAGES
            }
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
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
            1 -> 4
            3 -> 3
            4 -> 2
            else -> 4
        }
    }

    private fun isGridCategory(): Boolean = mode == M_IMAGES || mode == M_VIDEOS

    private fun reload() {
        actionMode?.finish()
        updateHeader()
        emptyBox.visibility = View.GONE
        if (isShowingFolderList()) {
            val span = gridSpanForFolders()
            recycler.layoutManager = if (span > 1) GridLayoutManager(this, span) else LinearLayoutManager(this)
            recycler.adapter = folderAdapter
            fetchFolders()
        } else {
            val span = gridSpanForFiles()
            recycler.layoutManager = if (span > 1) GridLayoutManager(this, span) else LinearLayoutManager(this)
            recycler.adapter = mediaAdapter
            allRows.clear()
            filteredRows.clear()
            offset = 0
            hasMore = true
            mediaAdapter.submit(emptyList())
            fetchMediaBatch()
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
            mediaAdapter.submit(ArrayList(filteredRows))
            showEmpty(filteredRows.isEmpty())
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
        if (loading) return
        loading = true
        loadingView.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                Media.queryBuckets(this@MediaBrowserActivity, baseUri(), mode, Prefs.showHidden)
            }
            loading = false
            loadingView.visibility = View.GONE
            allBuckets.clear()
            allBuckets.addAll(res)
            applyFilter()
            updateHeader()
        }
    }

    private fun fetchMediaBatch() {
        if (loading || !hasMore) return
        loading = true
        if (allRows.isEmpty()) loadingView.visibility = View.VISIBLE
        lifecycleScope.launch {
            val b = currentBucket
            val batch = withContext(Dispatchers.IO) {
                hasMore = false
                if (b != null && b.isFallbackDir) {
                    Media.queryFallbackFiles(b.bucketId, mode, Prefs.showHidden)
                } else {
                    queryAllRows()
                }
            }
            loading = false
            loadingView.visibility = View.GONE
            if (batch.isNotEmpty()) {
                allRows.addAll(batch)
            }
            applyFilter()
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

    private fun showViewOptionsDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_view_options, null)
        val cbApplyAll = v.findViewById<CheckBox>(R.id.cbApplyAll)
        val rgView = v.findViewById<RadioGroup>(R.id.rgView)
        val cbHideName = v.findViewById<CheckBox>(R.id.cbHideName)
        val rowSort = v.findViewById<View>(R.id.rowSort)
        val tvSortValue = v.findViewById<TextView>(R.id.tvSortValue)
        val cbShowHidden = v.findViewById<CheckBox>(R.id.cbShowHidden)

        cbApplyAll.isChecked = Prefs.applyAllFolders
        cbHideName.isChecked = Prefs.hideFileName
        cbShowHidden.isChecked = Prefs.showHidden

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
                    R.id.rbGrid3 -> 3
                    R.id.rbGrid2 -> 4
                    else -> 1
                }
                Prefs.hideFileName = cbHideName.isChecked
                Prefs.mediaSortKey = tempSortKey
                Prefs.mediaSortAsc = tempSortAsc
                Prefs.showHidden = cbShowHidden.isChecked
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

    private fun rowKey(row: MediaRow): String = "${row.id}:${row.path ?: row.name}"

    private fun onClickRow(row: MediaRow) {
        if (actionMode != null) {
            val k = rowKey(row)
            if (selected.containsKey(k)) selected.remove(k) else selected[k] = row
            if (selected.isEmpty()) {
                actionMode?.finish()
            } else {
                actionMode?.title = "${selected.size}件"
                mediaAdapter.notifyDataSetChanged()
            }
            return
        }
        openRow(row)
    }

    private fun startSelection(row: MediaRow) {
        if (actionMode == null) actionMode = startSupportActionMode(actionCb)
        selected[rowKey(row)] = row
        actionMode?.title = "${selected.size}件"
        mediaAdapter.notifyDataSetChanged()
    }

    private val actionCb = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0, 1, 0, R.string.select_all)
            menu.add(0, 2, 1, R.string.share)
            menu.add(0, 3, 2, R.string.delete)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            when (item.itemId) {
                1 -> {
                    selected.clear()
                    filteredRows.forEach { selected[rowKey(it)] = it }
                    actionMode?.title = "${selected.size}件"
                    mediaAdapter.notifyDataSetChanged()
                    return true
                }
                2 -> {
                    val items = selected.values.toList()
                    if (items.size == 1) shareRow(items.first())
                    else if (items.size > 1) shareRows(items)
                }
                3 -> {
                    val items = selected.values.toList()
                    AlertDialog.Builder(this@MediaBrowserActivity)
                        .setTitle(R.string.confirm_delete)
                        .setMessage("${items.size}件を削除しますか？")
                        .setPositiveButton(R.string.ok) { _, _ ->
                            deleteRows(items)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            mode.finish()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            selected.clear()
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
            startActivity(Intent(this, ImageViewerActivity::class.java))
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
            withContext(Dispatchers.IO) {
                for (row in items) {
                    try {
                        val ok = if (row.id >= 0) {
                            contentResolver.delete(uriFor(row), null, null) > 0
                        } else {
                            row.path?.let { File(it).delete() } ?: false
                        }
                        if (ok) count++
                    } catch (_: Throwable) {
                    }
                }
            }
            Util.toast(this@MediaBrowserActivity, "${count}件削除しました")
            reload()
        }
    }

    private inner class FolderAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (gridSpanForFolders() > 1) 1 else 0

        override fun getItemCount() = filteredBuckets.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = android.view.LayoutInflater.from(parent.context)
            val layout = if (viewType == 1) R.layout.item_media_folder else R.layout.item_file
            return object : RecyclerView.ViewHolder(inf.inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val b = filteredBuckets[position]
            if (holder.itemViewType == 1) {
                val thumb = holder.itemView.findViewById<ImageView>(R.id.thumb)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                name.text = "${b.name} (${b.count})"
                val key = "b:$mode:${b.bucketId}:${b.latestId}"
                thumb.tag = key
                val uri = if (b.latestId >= 0) Media.uriFor(b.latestId, mode) else null
                ThumbLoader.load(this@MediaBrowserActivity, key, mode, thumb, uri, b.samplePath)
            } else {
                val icon = holder.itemView.findViewById<ImageView>(R.id.icon)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                val sub = holder.itemView.findViewById<TextView>(R.id.sub)
                holder.itemView.findViewById<View>(R.id.check).visibility = View.GONE
                icon.setImageResource(R.drawable.ic_folder)
                name.text = "${b.name} (${b.count})"
                sub.text = Util.formatSize(b.totalBytes)
            }
            holder.itemView.setOnClickListener {
                currentBucket = b
                query = ""
                reload()
            }
        }
    }

    private inner class MediaAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var data: List<MediaRow> = emptyList()

        fun submit(l: List<MediaRow>) {
            data = l
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int) = if (gridSpanForFiles() > 1) 1 else 0

        override fun getItemCount() = data.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = android.view.LayoutInflater.from(parent.context)
            return if (viewType == 1) {
                object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_media_grid, parent, false)) {}
            } else {
                object : RecyclerView.ViewHolder(inflater.inflate(R.layout.item_file, parent, false)) {}
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = data[position]
            val isSel = selected.containsKey(rowKey(row))
            if (holder.itemViewType == 1) {
                val thumb = holder.itemView.findViewById<ImageView>(R.id.thumb)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                val check = holder.itemView.findViewById<View>(R.id.check)
                name.visibility = if (Prefs.hideFileName) View.GONE else View.VISIBLE
                name.text = row.name
                check.visibility = if (isSel) View.VISIBLE else View.GONE
                holder.itemView.setBackgroundColor(
                    if (isSel) ContextCompat.getColor(this@MediaBrowserActivity, R.color.select_bg) else 0
                )
                val key = "m:$mode:${row.id}:${row.path ?: row.name}"
                thumb.tag = key
                val uri = if (row.id >= 0) uriFor(row) else null
                ThumbLoader.load(this@MediaBrowserActivity, key, mode, thumb, uri, row.path)
                holder.itemView.setOnClickListener { onClickRow(row) }
                holder.itemView.setOnLongClickListener { startSelection(row); true }
            } else {
                val icon = holder.itemView.findViewById<ImageView>(R.id.icon)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                val sub = holder.itemView.findViewById<TextView>(R.id.sub)
                val check = holder.itemView.findViewById<View>(R.id.check)
                check.visibility = if (isSel) View.VISIBLE else View.GONE
                holder.itemView.setBackgroundColor(
                    if (isSel) ContextCompat.getColor(this@MediaBrowserActivity, R.color.select_bg) else 0
                )
                if (isGridCategory()) {
                    val key = "m:$mode:${row.id}:${row.path ?: row.name}"
                    icon.tag = key
                    val uri = if (row.id >= 0) uriFor(row) else null
                    ThumbLoader.load(this@MediaBrowserActivity, key, mode, icon, uri, row.path)
                } else {
                    icon.setImageResource(Util.iconFor(File(row.name)))
                }
                name.text = row.name
                sub.visibility = if (Prefs.mediaViewMode == 2) View.GONE else View.VISIBLE
                sub.text = "${Util.formatSize(row.size)} ・ ${Util.formatTime(row.mtime)}"
                holder.itemView.setOnClickListener { onClickRow(row) }
                holder.itemView.setOnLongClickListener { startSelection(row); true }
            }
        }
    }
}

object ThumbLoader {
    private val exec = Executors.newFixedThreadPool(4)
    private val cache = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(ctx: Context, key: String, mode: Int, iv: ImageView, uri: Uri?, path: String?) {
        val cached = cache.get(key)
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(if (mode == MediaBrowserActivity.M_VIDEOS) R.drawable.ic_video else R.drawable.ic_image)
        exec.execute {
            val bmp = decodeThumb(ctx, mode, uri, path)
            if (bmp != null) {
                cache.put(key, bmp)
                iv.post {
                    if (key == iv.tag) iv.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun decodeThumb(ctx: Context, mode: Int, uri: Uri?, path: String?): Bitmap? {
        if (uri != null && Build.VERSION.SDK_INT >= 29) {
            try {
                ctx.contentResolver.loadThumbnail(uri, Size(256, 256), null)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        if (path != null) {
            val f = File(path)
            if (f.exists()) {
                if (mode == MediaBrowserActivity.M_VIDEOS) {
                    try {
                        @Suppress("DEPRECATION")
                        ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)?.let { return it }
                    } catch (_: Throwable) {
                    }
                } else {
                    try {
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(path, opts)
                        var sample = 1
                        while (opts.outWidth / sample > 256 && opts.outHeight / sample > 256) {
                            sample *= 2
                        }
                        val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                        BitmapFactory.decodeFile(path, decOpts)?.let { return it }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return null
    }
}
