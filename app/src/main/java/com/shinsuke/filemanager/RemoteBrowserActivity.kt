package com.shinsuke.filemanager

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class RemoteBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONN = "conn"
        const val EXTRA_TITLE = "title"
    }

    private lateinit var conn: JSONObject
    private val stack = ArrayList<String>()
    private var cur = ""
    private val rows = ArrayList<Array<String>>()
    private lateinit var adapter: RemoteAdapter
    private var loading = false

    private val pickFile = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) doUpload(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        conn = JSONObject(intent.getStringExtra(EXTRA_CONN) ?: "{}")
        supportActionBar?.title = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.remote)
        val rec = findViewById<RecyclerView>(R.id.list)
        rec.layoutManager = LinearLayoutManager(this)
        adapter = RemoteAdapter()
        rec.adapter = adapter
        load("")
    }

    private fun connStr() = conn.toString()

    private fun load(path: String) {
        cur = path
        supportActionBar?.subtitle = if (path.isEmpty()) "/" else path
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (loading) return
        loading = true
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                FmCore.remoteList(connStr(), path)
            }
            loading = false
            rows.clear()
            rows.addAll(FmCore.parseEntries(raw))
            adapter.notifyDataSetChanged()
            if (rows.isEmpty()) {
                Util.toast(this@RemoteBrowserActivity, "項目がありません（または接続失敗）")
            }
        }
    }

    private fun remotePath(name: String) = if (cur.isEmpty()) "/$name" else "$cur/$name"

    private fun onItem(f: Array<String>) {
        val name = FmCore.unesc(f[0])
        val isDir = f[1] == "1"
        if (isDir) {
            stack.add(cur)
            load(remotePath(name))
        } else {
            download(f, name)
        }
    }

    private fun download(f: Array<String>, name: String) {
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        val pb = view.findViewById<ProgressBar>(R.id.pb)
        val tv = view.findViewById<TextView>(R.id.tv)
        pb.isIndeterminate = true
        val dlg = AlertDialog.Builder(this).setTitle(R.string.download).setView(view)
            .setCancelable(false).create()
        dlg.show()
        val dest = File(File(Util.extRoot, "Download"), name)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                FmCore.remoteDownload(connStr(), remotePath(name), dest.absolutePath)
            }
            dlg.dismiss()
            Util.toast(this@RemoteBrowserActivity, if (ok) "保存: Download/${dest.name}" else "ダウンロード失敗")
        }
    }

    private fun itemDialog(f: Array<String>) {
        val name = FmCore.unesc(f[0])
        val isDir = f[1] == "1"
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf(getString(R.string.download), getString(R.string.delete))) { _, which ->
                if (which == 0) {
                    download(f, name)
                } else {
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            FmCore.remoteDelete(connStr(), remotePath(name), isDir)
                        }
                        Util.toast(this@RemoteBrowserActivity, if (ok) "削除しました" else "削除失敗")
                        if (ok) load(cur)
                    }
                }
            }
            .show()
    }

    private fun mkdirDialog() {
        val input = android.widget.EditText(this)
        input.hint = "フォルダ名"
        AlertDialog.Builder(this)
            .setTitle(R.string.new_folder)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            FmCore.remoteMkdir(connStr(), remotePath(name))
                        }
                        Util.toast(this@RemoteBrowserActivity, if (ok) "作成しました" else "作成失敗")
                        if (ok) load(cur)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun doUpload(uri: Uri) {
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) {
                var n = "upload.bin"
                try {
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) n = c.getString(idx) ?: n
                        }
                    }
                } catch (_: Throwable) {
                }
                val tmp = File(cacheDir, n)
                try {
                    contentResolver.openInputStream(uri)?.use { inp ->
                        tmp.outputStream().use { out -> inp.copyTo(out, 65536) }
                    }
                } catch (_: Throwable) {
                    return@withContext null
                }
                tmp.absolutePath
            }
            if (name == null) {
                Util.toast(this@RemoteBrowserActivity, "読み込み失敗")
                return@launch
            }
            val fname = File(name).name
            val ok = withContext(Dispatchers.IO) {
                FmCore.remoteUpload(connStr(), name, remotePath(fname))
            }
            File(name).delete()
            Util.toast(this@RemoteBrowserActivity, if (ok) "アップロードしました" else "アップロード失敗")
            if (ok) load(cur)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, R.string.new_folder)
        menu.add(0, 2, 0, R.string.upload)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            1 -> {
                mkdirDialog()
                true
            }
            2 -> {
                pickFile.launch(arrayOf("*/*"))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        goBack()
        return true
    }

    override fun onBackPressed() {
        goBack()
    }

    private fun goBack() {
        if (stack.isNotEmpty()) load(stack.removeAt(stack.size - 1)) else finish()
    }

    private inner class RemoteAdapter : RecyclerView.Adapter<RemoteVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            RemoteVH(layoutInflater.inflate(R.layout.item_file, parent, false))

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(h: RemoteVH, position: Int) {
            val f = rows[position]
            if (f.size < 4) return
            val name = FmCore.unesc(f[0])
            val isDir = f[1] == "1"
            h.icon.setImageResource(if (isDir) R.drawable.ic_folder else R.drawable.ic_file)
            h.name.text = name
            h.sub.text = if (isDir) "フォルダ" else Util.formatSize(f[2].toLongOrNull() ?: 0L)
            h.check.visibility = View.GONE
            h.itemView.setOnClickListener { onItem(f) }
            h.itemView.setOnLongClickListener { itemDialog(f); true }
        }
    }
}

private class RemoteVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: android.widget.ImageView = v.findViewById(R.id.icon)
    val name: TextView = v.findViewById(R.id.name)
    val sub: TextView = v.findViewById(R.id.sub)
    val check: View = v.findViewById(R.id.check)
}