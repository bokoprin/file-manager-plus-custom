package com.shinsuke.filemanager

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
    }

    private var mode = M_IMAGES
    private val rows = ArrayList<MediaRow>()
    private lateinit var adapter: MediaAdapter
    private var loading = false
    private var offset = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_media)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        mode = intent.getIntExtra(EXTRA_MODE, M_IMAGES)
        supportActionBar?.title = when (mode) {
            M_IMAGES -> getString(R.string.images)
            M_VIDEOS -> getString(R.string.video)
            M_AUDIO -> getString(R.string.audio)
            M_DOCS -> getString(R.string.documents)
            else -> getString(R.string.recent)
        }
        val rec = findViewById<RecyclerView>(R.id.list)
        rec.layoutManager = if (mode == M_IMAGES || mode == M_VIDEOS)
            GridLayoutManager(this, 3) else LinearLayoutManager(this)
        adapter = MediaAdapter()
        rec.adapter = adapter
        rec.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                if (dy > 0 && lm.findLastVisibleItemPosition() >= adapter.itemCount - 8) fetch()
            }
        })
        reload()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menuInflater.inflate(R.menu.menu_media, menu)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == R.id.media_refresh) {
            reload()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun reload() {
        rows.clear()
        offset = 0
        adapter.submit(emptyList())
        fetch()
    }

    private fun fetch() {
        if (loading) return
        loading = true
        lifecycleScope.launch {
            val batch = withContext(Dispatchers.IO) { queryBatch(offset) }
            loading = false
            offset += batch.size
            if (batch.isNotEmpty()) {
                rows.addAll(batch)
                adapter.submit(ArrayList(rows))
            }
        }
    }

    private fun sortClause(): String = when (mode) {
        M_IMAGES -> "${MediaStore.Images.Media.DATE_ADDED} DESC"
        M_VIDEOS -> "${MediaStore.Video.Media.DATE_ADDED} DESC"
        M_AUDIO -> "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        M_DOCS -> "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
        else -> "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"
    }

    private fun queryBatch(off: Int): List<MediaRow> {
        val uri: Uri
        var sel: String? = null
        var args: Array<String>? = null
        when (mode) {
            M_IMAGES -> uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            M_VIDEOS -> uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            M_AUDIO -> uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            M_DOCS -> {
                uri = MediaStore.Files.getContentUri("external")
                val d = Media.docSelection()
                sel = d.first
                args = d.second
            }
            else -> uri = MediaStore.Files.getContentUri("external")
        }
        return Media.query(this, uri, sel, args, "${sortClause()} LIMIT 200 OFFSET $off")
    }

    private fun uriFor(row: MediaRow): Uri = Media.uriFor(row.id, mode)

    private fun openRow(row: MediaRow) {
        Util.openUri(this, uriFor(row), row.mime ?: Util.mimeFor(File(row.name)))
    }

    private fun shareRow(row: MediaRow) {
        try {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = row.mime ?: Util.mimeFor(File(row.name))
                putExtra(Intent.EXTRA_STREAM, uriFor(row))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, null))
        } catch (t: Throwable) {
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
                            contentResolver.delete(uriFor(row), null, null)
                            rows.remove(row)
                            adapter.submit(ArrayList(rows))
                        } catch (t: Throwable) {
                            Util.toast(this, "削除失敗")
                        }
                    }
                }
            }
            .show()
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
                val uri = uriFor(row)
                thumb.tag = "$mode:${row.id}"
                ThumbLoader.load(this@MediaBrowserActivity, row, mode, thumb, uri)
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
    private val exec = Executors.newFixedThreadPool(2)
    private val cache = LruCache<String, Bitmap>(120)

    fun load(ctx: Context, row: MediaRow, mode: Int, iv: ImageView, uri: Uri) {
        val key = "$mode:${row.id}"
        val cached = cache.get(key)
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(R.drawable.ic_file)
        exec.execute {
            val bmp: Bitmap? = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ctx.contentResolver.loadThumbnail(uri, Size(256, 256), null)
                } else null
            } catch (t: Throwable) {
                null
            }
            if (bmp != null) {
                cache.put(key, bmp)
                iv.post {
                    if (key == iv.tag) iv.setImageBitmap(bmp)
                }
            }
        }
    }
}