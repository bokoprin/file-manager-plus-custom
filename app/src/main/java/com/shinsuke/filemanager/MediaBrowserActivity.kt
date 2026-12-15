package com.shinsuke.filemanager

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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

    private val buckets = ArrayList<MediaBucket>()
    private val rows = ArrayList<MediaRow>()
    private lateinit var recycler: RecyclerView
    private lateinit var loadingView: ProgressBar
    private lateinit var emptyView: TextView
    private lateinit var folderAdapter: FolderAdapter
    private lateinit var mediaAdapter: MediaAdapter

    private var loading = false
    private var hasMore = true
    private var offset = 0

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
        emptyView = findViewById(R.id.empty)

        folderAdapter = FolderAdapter()
        mediaAdapter = MediaAdapter()

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (isShowingFolderList() || !hasMore || loading) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                if (dy > 0 && lm.findLastVisibleItemPosition() >= mediaAdapter.itemCount - 8) {
                    fetchMediaBatch()
                }
            }
        })
        reload()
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
        supportActionBar?.title = b?.name ?: baseTitle()
        supportActionBar?.subtitle = when {
            b != null -> "${b.count}件 ・ ${Util.formatSize(b.totalBytes)}"
            isShowingFolderList() && buckets.isNotEmpty() -> "${buckets.size} フォルダ"
            else -> null
        }
        invalidateOptionsMenu()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (currentBucket != null) {
            currentBucket = null
            reload()
            return true
        }
        finish()
        return true
    }

    override fun onBackPressed() {
        if (currentBucket != null) {
            currentBucket = null
            reload()
        } else {
            super.onBackPressed()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_media, menu)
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

    private fun reload() {
        updateHeader()
        emptyView.visibility = View.GONE
        if (isShowingFolderList()) {
            recycler.layoutManager = if (mode == M_IMAGES || mode == M_VIDEOS)
                GridLayoutManager(this, 2) else LinearLayoutManager(this)
            recycler.adapter = folderAdapter
            fetchFolders()
        } else {
            recycler.layoutManager = if (mode == M_IMAGES || mode == M_VIDEOS)
                GridLayoutManager(this, 3) else LinearLayoutManager(this)
            recycler.adapter = mediaAdapter
            rows.clear()
            offset = 0
            hasMore = true
            mediaAdapter.submit(emptyList())
            fetchMediaBatch()
        }
    }

    private fun fetchFolders() {
        if (loading) return
        loading = true
        loadingView.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                Media.queryBuckets(this@MediaBrowserActivity, baseUri(), mode)
            }
            loading = false
            loadingView.visibility = View.GONE
            buckets.clear()
            buckets.addAll(res)
            folderAdapter.notifyDataSetChanged()
            emptyView.visibility = if (buckets.isEmpty()) View.VISIBLE else View.GONE
            updateHeader()
        }
    }

    private fun fetchMediaBatch() {
        if (loading || !hasMore) return
        loading = true
        if (rows.isEmpty()) loadingView.visibility = View.VISIBLE
        lifecycleScope.launch {
            val b = currentBucket
            val batch = withContext(Dispatchers.IO) {
                if (b != null && b.isFallbackDir) {
                    hasMore = false
                    Media.queryFallbackFiles(b.bucketId, mode)
                } else {
                    queryBatch(offset)
                }
            }
            loading = false
            loadingView.visibility = View.GONE
            if (b == null || !b.isFallbackDir) {
                offset += batch.size
                if (batch.size < PAGE_SIZE) hasMore = false
            }
            if (batch.isNotEmpty()) {
                rows.addAll(batch)
                mediaAdapter.submit(ArrayList(rows))
            }
            emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun baseUri(): Uri = when (mode) {
        M_IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        M_VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        M_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Files.getContentUri("external")
    }

    private fun sortColumn(): String = when (mode) {
        M_IMAGES -> MediaStore.Images.Media.DATE_ADDED
        M_VIDEOS -> MediaStore.Video.Media.DATE_ADDED
        M_AUDIO -> MediaStore.Audio.Media.DATE_ADDED
        else -> MediaStore.Files.FileColumns.DATE_MODIFIED
    }

    private fun queryBatch(off: Int): List<MediaRow> {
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
        return Media.queryPaged(this, uri, sel, args, sortColumn(), true, PAGE_SIZE, off)
    }

    private fun uriFor(row: MediaRow): Uri {
        if (row.id >= 0) return Media.uriFor(row.id, mode)
        val p = row.path ?: return Uri.EMPTY
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", File(p))
    }

    private fun openRow(row: MediaRow) {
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

    private fun rowDialog(row: MediaRow) {
        AlertDialog.Builder(this)
            .setTitle(row.name)
            .setItems(arrayOf(getString(R.string.open), getString(R.string.share), getString(R.string.delete))) { _, which ->
                when (which) {
                    0 -> openRow(row)
                    1 -> shareRow(row)
                    2 -> {
                        try {
                            val ok = if (row.id >= 0) {
                                contentResolver.delete(uriFor(row), null, null) > 0
                            } else {
                                row.path?.let { File(it).delete() } ?: false
                            }
                            if (ok) {
                                rows.remove(row)
                                mediaAdapter.submit(ArrayList(rows))
                                emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                            } else {
                                Util.toast(this, "削除失敗")
                            }
                        } catch (_: Throwable) {
                            Util.toast(this, "削除失敗")
                        }
                    }
                }
            }
            .show()
    }

    private inner class FolderAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (mode == M_AUDIO) 0 else 1

        override fun getItemCount() = buckets.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = android.view.LayoutInflater.from(parent.context)
            val layout = if (viewType == 1) R.layout.item_media_folder else R.layout.item_file
            return object : RecyclerView.ViewHolder(inf.inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val b = buckets[position]
            if (holder.itemViewType == 1) {
                val thumb = holder.itemView.findViewById<ImageView>(R.id.thumb)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                val sub = holder.itemView.findViewById<TextView>(R.id.sub)
                name.text = b.name
                sub.text = "${b.count}件 ・ ${Util.formatSize(b.totalBytes)}"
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
                name.text = b.name
                sub.text = "${b.count}件 ・ ${Util.formatSize(b.totalBytes)}"
            }
            holder.itemView.setOnClickListener {
                currentBucket = b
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

        override fun getItemViewType(position: Int) = if (isGrid()) 1 else 0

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
            if (holder.itemViewType == 1) {
                val thumb = holder.itemView.findViewById<ImageView>(R.id.thumb)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                name.text = row.name
                val key = "m:$mode:${row.id}:${row.path ?: row.name}"
                thumb.tag = key
                val uri = if (row.id >= 0) uriFor(row) else null
                ThumbLoader.load(this@MediaBrowserActivity, key, mode, thumb, uri, row.path)
                holder.itemView.setOnClickListener { openRow(row) }
                holder.itemView.setOnLongClickListener { rowDialog(row); true }
            } else {
                val icon = holder.itemView.findViewById<ImageView>(R.id.icon)
                val name = holder.itemView.findViewById<TextView>(R.id.name)
                val sub = holder.itemView.findViewById<TextView>(R.id.sub)
                val check = holder.itemView.findViewById<View>(R.id.check)
                check.visibility = View.GONE
                icon.setImageResource(Util.iconFor(File(row.name)))
                name.text = row.name
                sub.text = "${Util.formatSize(row.size)} ・ ${Util.formatTime(row.mtime)}"
                holder.itemView.setOnClickListener { openRow(row) }
                holder.itemView.setOnLongClickListener { rowDialog(row); true }
            }
        }
    }

    private fun isGrid() = mode == M_IMAGES || mode == M_VIDEOS
}

object ThumbLoader {
    private val exec = Executors.newFixedThreadPool(4)
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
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
