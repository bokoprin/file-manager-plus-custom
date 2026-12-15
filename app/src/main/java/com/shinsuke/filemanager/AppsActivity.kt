package com.shinsuke.filemanager

import android.content.pm.ApplicationInfo
import android.app.usage.StorageStatsManager
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
import android.os.storage.StorageManager
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
        var size: Long,
        val sys: Boolean
    )

    private val rows = ArrayList<AppRow>()
    private lateinit var adapter: AppAdapter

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
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val pm = packageManager
                pm.getInstalledApplications(0).map { ai ->
                    AppRow(
                        pm.getApplicationLabel(ai).toString(),
                        ai.packageName,
                        ai.loadIcon(pm),
                        File(ai.sourceDir),
                        -1L,
                        ai.flags and ApplicationInfo.FLAG_SYSTEM != 0
                    )
                }.sortedBy { it.label.lowercase() }
            }
            rows.clear()
            rows.addAll(list)
            adapter.notifyDataSetChanged()
            withContext(Dispatchers.IO) {
                val ss = getSystemService(StorageStatsManager::class.java)
                val uuid = getSystemService(StorageManager::class.java).getUuidForPath(Util.extRoot)
                rows.forEachIndexed { i, r ->
                    r.size = try {
                        val s = ss?.queryStatsForPackage(uuid, r.pkg, Process.myUserHandle())
                        if (s != null) s.appBytes + s.dataBytes else r.src.length()
                    } catch (t: Throwable) {
                        r.src.length()
                    }
                    if (i % 15 == 0) runOnUiThread { adapter.notifyDataSetChanged() }
                }
            }
            adapter.notifyDataSetChanged()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun appDialog(r: AppRow) {
        val pm = packageManager
        val items = mutableListOf(getString(R.string.open), getString(R.string.share))
        if (!r.sys) items.add(getString(R.string.uninstall))
        items.add("キャンセル")
        AlertDialog.Builder(this)
            .setTitle(r.label)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    getString(R.string.open) -> {
                        val li = pm.getLaunchIntentForPackage(r.pkg)
                        if (li != null) startActivity(li) else Util.toast(this, "起動できません")
                    }
                    getString(R.string.share) -> {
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
                    getString(R.string.uninstall) -> {
                        startActivity(Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:${r.pkg}")))
                    }
                }
            }
            .show()
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppRowVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            AppRowVH(layoutInflater.inflate(R.layout.item_app, parent, false))

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(h: AppRowVH, position: Int) {
            val r = rows[position]
            h.icon.setImageDrawable(r.icon)
            h.name.text = r.label
            h.sub.text = buildString {
                if (r.size >= 0) append(Util.formatSize(r.size))
                else append("---")
                if (r.sys) append(" ・ ").append(getString(R.string.system))
                append(" ・ ").append(r.pkg)
            }
            h.itemView.setOnClickListener { appDialog(r) }
        }
    }
}

private class AppRowVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: ImageView = v.findViewById(R.id.icon)
    val name: TextView = v.findViewById(R.id.name)
    val sub: TextView = v.findViewById(R.id.sub)
}
