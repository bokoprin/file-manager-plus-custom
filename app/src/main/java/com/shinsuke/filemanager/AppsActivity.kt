package com.shinsuke.filemanager

import android.app.usage.StorageStatsManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.storage.StorageManager
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ActionMode
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AppsActivity : AppCompatActivity() {

    private class AppRow(
        val label: String,
        val pkg: String,
        val icon: Drawable,
        val src: File,
        var size: Long
    )

    private val allRows = ArrayList<AppRow>()
    private val filteredRows = ArrayList<AppRow>()
    private val selected = LinkedHashSet<String>()
    private var actionMode: ActionMode? = null
    private var query = ""
    private lateinit var adapter: AppAdapter

    private val uninstallQueue = ArrayDeque<String>()
    private val uninstallLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (uninstallQueue.isNotEmpty()) {
            launchNextUninstall()
        } else {
            loadApps()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        supportActionBar?.title = getString(R.string.apps)
        val rec = findViewById<RecyclerView>(R.id.list)
        rec.layoutManager = LinearLayoutManager(this)
        adapter = AppAdapter()
        rec.adapter = adapter
        findViewById<FastScrollerView>(R.id.fastScroller).attach(rec) { pos ->
            val r = filteredRows.getOrNull(pos) ?: return@attach ""
            val head = r.label.take(1).uppercase()
            "$head\n${pos + 1} / ${filteredRows.size}"
        }
        loadApps()
    }

    private fun loadApps() {
        actionMode?.finish()
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val pm = packageManager
                pm.getInstalledApplications(0)
                    .filter { ai ->
                        (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                            ai.packageName != packageName
                    }
                    .map { ai ->
                        AppRow(
                            pm.getApplicationLabel(ai).toString(),
                            ai.packageName,
                            ai.loadIcon(pm),
                            File(ai.sourceDir),
                            -1L
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }
            allRows.clear()
            allRows.addAll(list)
            applyFilter()
            supportActionBar?.subtitle = "${allRows.size}件"

            withContext(Dispatchers.IO) {
                val ss = getSystemService(StorageStatsManager::class.java)
                val uuid = getSystemService(StorageManager::class.java).getUuidForPath(Util.extRoot)
                allRows.forEachIndexed { i, r ->
                    r.size = try {
                        val s = ss?.queryStatsForPackage(uuid, r.pkg, Process.myUserHandle())
                        if (s != null) s.appBytes + s.dataBytes else r.src.length()
                    } catch (_: Throwable) {
                        r.src.length()
                    }
                    if (i % 15 == 0) runOnUiThread { adapter.notifyDataSetChanged() }
                }
            }
            adapter.notifyDataSetChanged()
        }
    }

    private fun applyFilter() {
        filteredRows.clear()
        if (query.isEmpty()) filteredRows.addAll(allRows)
        else filteredRows.addAll(allRows.filter {
            it.label.contains(query, true) || it.pkg.contains(query, true)
        })
        adapter.notifyDataSetChanged()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        val searchItem = menu.add(0, 1, 0, R.string.search)
        searchItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM or MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW)
        val sv = SearchView(this)
        sv.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?): Boolean = true
            override fun onQueryTextChange(q: String?): Boolean {
                query = q ?: ""
                applyFilter()
                return true
            }
        })
        searchItem.actionView = sv
        return true
    }

    override fun onSupportNavigateUp(): Boolean {
        if (actionMode != null) {
            actionMode?.finish()
            return true
        }
        finish()
        return true
    }

    override fun onBackPressed() {
        if (actionMode != null) {
            actionMode?.finish()
        } else {
            super.onBackPressed()
        }
    }

    private fun onRowClick(r: AppRow) {
        if (actionMode != null) {
            if (!selected.add(r.pkg)) selected.remove(r.pkg)
            if (selected.isEmpty()) {
                actionMode?.finish()
            } else {
                actionMode?.title = "${selected.size}件"
                adapter.notifyDataSetChanged()
            }
            return
        }
        appDialog(r)
    }

    private fun startSelection(r: AppRow) {
        if (actionMode == null) actionMode = startSupportActionMode(actionCb)
        selected.add(r.pkg)
        actionMode?.title = "${selected.size}件"
        adapter.notifyDataSetChanged()
    }

    private val actionCb = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menuInflater.inflate(R.menu.menu_apps_action, menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            return when (item.itemId) {
                R.id.act_select_all -> {
                    selected.clear()
                    filteredRows.forEach { selected.add(it.pkg) }
                    actionMode?.title = "${selected.size}件"
                    adapter.notifyDataSetChanged()
                    true
                }
                R.id.act_uninstall -> {
                    val targets = selected.toList()
                    if (targets.isEmpty()) return true
                    AlertDialog.Builder(this@AppsActivity)
                        .setTitle(R.string.uninstall)
                        .setMessage("選択した ${targets.size} 個のアプリをアンインストールしますか？")
                        .setPositiveButton(R.string.ok) { _, _ ->
                            mode.finish()
                            uninstallQueue.clear()
                            uninstallQueue.addAll(targets)
                            launchNextUninstall()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                    true
                }
                else -> false
            }
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            selected.clear()
            adapter.notifyDataSetChanged()
        }
    }

    private fun launchNextUninstall() {
        val pkg = uninstallQueue.removeFirstOrNull() ?: return
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
        uninstallLauncher.launch(intent)
    }

    private fun appDialog(r: AppRow) {
        val pm = packageManager
        val items = arrayOf(
            getString(R.string.open),
            getString(R.string.share),
            getString(R.string.uninstall),
            getString(R.string.cancel)
        )
        AlertDialog.Builder(this)
            .setTitle(r.label)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val li = pm.getLaunchIntentForPackage(r.pkg)
                        if (li != null) startActivity(li) else Util.toast(this, "起動できません")
                    }
                    1 -> {
                        lifecycleScope.launch {
                            val uri = withContext(Dispatchers.IO) {
                                try {
                                    FileProvider.getUriForFile(this@AppsActivity, "$packageName.fileprovider", r.src)
                                } catch (_: Throwable) {
                                    try {
                                        val tmp = File(cacheDir, "${r.pkg}.apk")
                                        r.src.inputStream().use { inp -> tmp.outputStream().use { out -> inp.copyTo(out, 65536) } }
                                        FileProvider.getUriForFile(this@AppsActivity, "$packageName.fileprovider", tmp)
                                    } catch (_: Throwable) {
                                        null
                                    }
                                }
                            }
                            if (uri != null) {
                                val i = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/vnd.android.package-archive"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(i, null))
                            } else {
                                Util.toast(this@AppsActivity, "共有できません")
                            }
                        }
                    }
                    2 -> {
                        uninstallQueue.clear()
                        uninstallQueue.add(r.pkg)
                        launchNextUninstall()
                    }
                }
            }
            .show()
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppRowVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            AppRowVH(layoutInflater.inflate(R.layout.item_app, parent, false))

        override fun getItemCount() = filteredRows.size

        override fun onBindViewHolder(h: AppRowVH, position: Int) {
            val r = filteredRows[position]
            val isSel = selected.contains(r.pkg)
            h.icon.setImageDrawable(r.icon)
            h.name.text = r.label
            h.sub.text = buildString {
                if (r.size >= 0) append(Util.formatSize(r.size))
                else append("---")
                append(" ・ ").append(r.pkg)
            }
            h.check.visibility = if (isSel) View.VISIBLE else View.GONE
            h.itemView.setBackgroundColor(
                if (isSel) ContextCompat.getColor(this@AppsActivity, R.color.select_bg) else 0
            )
            h.itemView.setOnClickListener { onRowClick(r) }
            h.itemView.setOnLongClickListener { startSelection(r); true }
        }
    }
}

private class AppRowVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: ImageView = v.findViewById(R.id.icon)
    val name: TextView = v.findViewById(R.id.name)
    val sub: TextView = v.findViewById(R.id.sub)
    val check: View = v.findViewById(R.id.check)
}
