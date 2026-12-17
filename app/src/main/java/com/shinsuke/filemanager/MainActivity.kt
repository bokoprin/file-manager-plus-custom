package com.shinsuke.filemanager

import android.Manifest
import android.app.usage.StorageStatsManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.Process
import android.os.storage.StorageManager
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private class Tile(val title: String, val icon: Int)

    private lateinit var tiles: List<Tile>
    private lateinit var adapter: TileAdapter
    private lateinit var drawer: DrawerLayout
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_menu)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        tiles = listOf(
            Tile(getString(R.string.main_storage), R.drawable.ic_storage),
            Tile(getString(R.string.download), R.drawable.ic_download),
            Tile(getString(R.string.storage_analysis), R.drawable.ic_analytics),
            Tile(getString(R.string.images), R.drawable.ic_image),
            Tile(getString(R.string.audio), R.drawable.ic_audio),
            Tile(getString(R.string.video), R.drawable.ic_video),
            Tile(getString(R.string.documents), R.drawable.ic_doc),
            Tile(getString(R.string.apps), R.drawable.ic_app),
            Tile(getString(R.string.recent), R.drawable.ic_recent),
            Tile(getString(R.string.cloud), R.drawable.ic_cloud),
            Tile(getString(R.string.remote), R.drawable.ic_remote),
            Tile(getString(R.string.network), R.drawable.ic_network),
            Tile(getString(R.string.trash), R.drawable.ic_trash)
        )
        val grid = findViewById<RecyclerView>(R.id.grid)
        grid.layoutManager = GridLayoutManager(this, 3)
        adapter = TileAdapter()
        grid.adapter = adapter

        findViewById<TextView>(R.id.banner).setOnClickListener { requestPermission() }
        drawer = findViewById(R.id.drawer)
        findViewById<TextView>(R.id.drawerHome).setOnClickListener { drawer.closeDrawer(GravityCompat.START) }
        findViewById<TextView>(R.id.drawerFavorites).setOnClickListener {
            drawer.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, FileBrowserActivity::class.java)
                .putExtra(FileBrowserActivity.EXTRA_MODE, FileBrowserActivity.MODE_FAVS))
        }
        findViewById<TextView>(R.id.drawerSettings).setOnClickListener {
            drawer.closeDrawer(GravityCompat.START)
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<TextView>(R.id.drawerAbout).setOnClickListener {
            drawer.closeDrawer(GravityCompat.START)
            AlertDialog.Builder(this)
                .setTitle(R.string.about)
                .setMessage(R.string.about_text)
                .setPositiveButton(R.string.ok, null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        findViewById<TextView>(R.id.banner).visibility =
            if (hasAllAccess()) View.GONE else View.VISIBLE
        refreshTiles()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_home, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                drawer.openDrawer(GravityCompat.START)
                true
            }
            R.id.home_refresh -> {
                refreshTiles()
                true
            }
            R.id.home_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            R.id.home_about -> {
                AlertDialog.Builder(this)
                    .setTitle(R.string.about)
                    .setMessage(R.string.about_text)
                    .setPositiveButton(R.string.ok, null)
                    .show()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun hasAllAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    private fun requestPermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (hasAllAccess()) return
            AlertDialog.Builder(this)
                .setTitle(R.string.permission_required)
                .setMessage("「すべてのファイルへのアクセス」を許可すると、すべての機能をフルに利用できます。")
                .setPositiveButton(R.string.ok) { _, _ ->
                    try {
                        startActivity(Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName")
                        ))
                    } catch (t: Throwable) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                1
            )
        }
    }

    private fun refreshTiles() {
        job?.cancel()
        job = lifecycleScope.launch {
            launch {
                val r = withContext(Dispatchers.IO) {
                    val st = StatFs(Util.extRoot.path)
                    longArrayOf(st.totalBytes, st.freeBytes)
                }
                adapter.update(0, "${Util.formatSize(r[0] - r[1])} / ${Util.formatSize(r[0])}")
            }
            launch {
                val r = withContext(Dispatchers.IO) {
                    val dl = File(Util.extRoot, "Download")
                    if (dl.isDirectory) {
                        val parts = FmCore.walkStat(dl.absolutePath).split('\u0001')
                        val bytes = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                        val cnt = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                        if (cnt > 0 || bytes > 0) return@withContext longArrayOf(cnt, bytes)
                    }
                    Media.aggregate(
                        this@MainActivity,
                        MediaStore.Files.getContentUri("external"),
                        "${MediaStore.Files.FileColumns.DATA} LIKE ?",
                        arrayOf("%/Download/%")
                    )
                }
                if (r != null) adapter.update(1, "${Util.formatSize(r[1])} (${r[0]})")
            }
            launch {
                val r = withContext(Dispatchers.IO) {
                    val st = StatFs(Util.extRoot.path)
                    val pct = if (st.totalBytes > 0) (st.totalBytes - st.freeBytes) * 100 / st.totalBytes else 0
                    "$pct% 使用中"
                }
                adapter.update(2, r)
            }
            launch { updateAgg(3, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null, null) }
            launch { updateAgg(4, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null, null) }
            launch { updateAgg(5, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null, null) }
            launch {
                val (sel, args) = Media.docSelection()
                updateAgg(6, MediaStore.Files.getContentUri("external"), sel, args)
            }
            launch {
                val r = withContext(Dispatchers.IO) {
                    val pm = packageManager
                    val apps = pm.getInstalledApplications(0)
                    var bytes = 0L
                    val ss = getSystemService(StorageStatsManager::class.java)
                    val uuid = getSystemService(StorageManager::class.java).getUuidForPath(Util.extRoot)
                    apps.forEach { ai ->
                        bytes += try {
                            val s = ss?.queryStatsForPackage(uuid, ai.packageName, Process.myUserHandle())
                            if (s != null) s.appBytes + s.dataBytes else File(ai.sourceDir).length()
                        } catch (t: Throwable) {
                            try { File(ai.sourceDir).length() } catch (_: Throwable) { 0L }
                        }
                    }
                    longArrayOf(apps.size.toLong(), bytes)
                }
                adapter.update(7, "${Util.formatSize(r[1])} (${r[0]})")
            }
            launch {
                val r = withContext(Dispatchers.IO) {
                    val rows = Media.queryPaged(
                        this@MainActivity,
                        MediaStore.Files.getContentUri("external"),
                        null, null,
                        MediaStore.Files.FileColumns.DATE_MODIFIED,
                        true,
                        2000,
                        0
                    )
                    longArrayOf(rows.size.toLong(), rows.sumOf { it.size })
                }
                if (r[0] > 0) adapter.update(8, "${Util.formatSize(r[1])} (${r[0]})")
            }
            launch {
                val (s, n) = withContext(Dispatchers.IO) { FileOps.trashStats() }
                adapter.update(12, if (n > 0) Util.formatSize(s) else "0 B")
            }
            launch {
                val c = Conns.countOf(this@MainActivity, listOf("webdav"))
                val r = Conns.countOf(this@MainActivity, listOf("ftp"))
                adapter.update(9, "($c)")
                adapter.update(10, "($r)")
                adapter.update(11, "LAN")
            }
        }
    }

    private suspend fun updateAgg(pos: Int, uri: Uri, sel: String?, args: Array<String>?) {
        val a = withContext(Dispatchers.IO) { Media.aggregate(this@MainActivity, uri, sel, args) }
        if (a != null) adapter.update(pos, "${Util.formatSize(a[1])} (${a[0]})")
    }

    private fun onTileClick(pos: Int) {
        when (pos) {
            0 -> openBrowser(Util.extRoot.absolutePath, FileBrowserActivity.MODE_NORMAL)
            1 -> openBrowser(File(Util.extRoot, "Download").absolutePath, FileBrowserActivity.MODE_NORMAL)
            2 -> startActivity(Intent(this, StorageActivity::class.java))
            3 -> startActivity(Intent(this, MediaBrowserActivity::class.java).putExtra(MediaBrowserActivity.EXTRA_MODE, MediaBrowserActivity.M_IMAGES))
            4 -> startActivity(Intent(this, MediaBrowserActivity::class.java).putExtra(MediaBrowserActivity.EXTRA_MODE, MediaBrowserActivity.M_AUDIO))
            5 -> startActivity(Intent(this, MediaBrowserActivity::class.java).putExtra(MediaBrowserActivity.EXTRA_MODE, MediaBrowserActivity.M_VIDEOS))
            6 -> startActivity(Intent(this, MediaBrowserActivity::class.java).putExtra(MediaBrowserActivity.EXTRA_MODE, MediaBrowserActivity.M_DOCS))
            7 -> startActivity(Intent(this, AppsActivity::class.java))
            8 -> startActivity(Intent(this, MediaBrowserActivity::class.java).putExtra(MediaBrowserActivity.EXTRA_MODE, MediaBrowserActivity.M_RECENT))
            9 -> startActivity(Intent(this, RemoteActivity::class.java).putExtra(RemoteActivity.EXTRA_KIND, "cloud"))
            10 -> startActivity(Intent(this, RemoteActivity::class.java).putExtra(RemoteActivity.EXTRA_KIND, "remote"))
            11 -> startActivity(Intent(this, NetworkActivity::class.java))
            12 -> openBrowser("", FileBrowserActivity.MODE_TRASH)
        }
    }

    private fun openBrowser(path: String, mode: Int) {
        startActivity(Intent(this, FileBrowserActivity::class.java)
            .putExtra(FileBrowserActivity.EXTRA_PATH, path)
            .putExtra(FileBrowserActivity.EXTRA_MODE, mode))
    }

    private inner class TileAdapter : RecyclerView.Adapter<MainVH>() {
        private val subs = HashMap<Int, String>()

        fun update(pos: Int, text: String) {
            if (subs[pos] == text && MediaCache.homeSubs[pos] == text) return
            subs[pos] = text
            MediaCache.homeSubs[pos] = text
            notifyItemChanged(pos)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            MainVH(layoutInflater.inflate(R.layout.item_home, parent, false))

        override fun getItemCount() = tiles.size

        override fun onBindViewHolder(h: MainVH, position: Int) {
            h.icon.setImageResource(tiles[position].icon)
            h.title.text = tiles[position].title
            h.sub.text = subs[position] ?: MediaCache.homeSubs[position] ?: "..."
            h.itemView.setOnClickListener { onTileClick(position) }
        }
    }
}

private class MainVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: ImageView = v.findViewById(R.id.icon)
    val title: TextView = v.findViewById(R.id.title)
    val sub: TextView = v.findViewById(R.id.sub)
}
