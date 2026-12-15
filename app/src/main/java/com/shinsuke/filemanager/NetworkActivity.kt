package com.shinsuke.filemanager

import android.content.Intent
import android.os.Bundle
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

class NetworkActivity : AppCompatActivity() {

    private val rows = ArrayList<Array<String>>() // kind, host, port
    private lateinit var adapter: NetAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        supportActionBar?.title = getString(R.string.network)
        supportActionBar?.subtitle = "mDNS でLANを探索します"
        val rec = findViewById<RecyclerView>(R.id.list)
        rec.layoutManager = LinearLayoutManager(this)
        adapter = NetAdapter()
        rec.adapter = adapter
        discover()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun discover() {
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        val pb = view.findViewById<ProgressBar>(R.id.pb)
        val tv = view.findViewById<TextView>(R.id.tv)
        pb.isIndeterminate = true
        tv.text = "LANを探索中..."
        val dlg = AlertDialog.Builder(this).setTitle(R.string.network).setView(view)
            .setCancelable(false).create()
        dlg.show()
        lifecycleScope.launch {
            val raw = withContext(Dispatchers.IO) {
                val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                val lock = wm?.createMulticastLock("fm_mdns")?.apply {
                    setReferenceCounted(false)
                    try { acquire() } catch (_: Throwable) {}
                }
                try {
                    FmCore.discover(3000)
                } finally {
                    try { if (lock?.isHeld == true) lock.release() } catch (_: Throwable) {}
                }
            }
            dlg.dismiss()
            rows.clear()
            for (line in raw.split('\u0002')) {
                if (line.isEmpty()) continue
                val p = line.split('\u0001')
                if (p.size >= 3) rows.add(arrayOf(FmCore.unesc(p[0]), FmCore.unesc(p[1]), p[2]))
            }
            adapter.notifyDataSetChanged()
            if (rows.isEmpty()) Util.toast(this@NetworkActivity, "デバイスが見つかりません")
        }
    }

    private fun openRow(r: Array<String>) {
        val kind = r[0]
        val host = r[1]
        val port = r[2].toIntOrNull() ?: if (kind == "ftp") 21 else 80
        when (kind) {
            "ftp" -> {
                val o = JSONObject()
                o.put("type", "ftp"); o.put("host", host); o.put("port", port)
                o.put("user", "anonymous"); o.put("pass", "anonymous")
                open(o, host)
            }
            "webdav" -> authDialog(kind, host, port)
            else -> Util.toast(this, "SMB のブラウズは未対応です")
        }
    }

    private fun authDialog(kind: String, host: String, port: Int) {
        val v = layoutInflater.inflate(R.layout.dialog_conn, null)
        v.findViewById<TextView>(R.id.inHost).text = host
        v.findViewById<TextView>(R.id.inPort).text = port.toString()
        AlertDialog.Builder(this)
            .setTitle("$host 認証")
            .setView(v)
            .setPositiveButton(R.string.ok) { _, _ ->
                val o = JSONObject()
                o.put("type", kind); o.put("host", host); o.put("port", port)
                o.put("user", v.findViewById<TextView>(R.id.inUser).text.toString())
                o.put("pass", v.findViewById<TextView>(R.id.inPass).text.toString())
                open(o, host)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun manualDialog() {
        AlertDialog.Builder(this)
            .setTitle("手動接続")
            .setItems(arrayOf("FTP", "WebDAV")) { _, which ->
                val type = if (which == 0) "ftp" else "webdav"
                val v = layoutInflater.inflate(R.layout.dialog_conn, null)
                AlertDialog.Builder(this)
                    .setTitle(type)
                    .setView(v)
                    .setPositiveButton(R.string.ok) { _, _ ->
                        val host = v.findViewById<TextView>(R.id.inHost).text.toString().trim()
                        val port = v.findViewById<TextView>(R.id.inPort).text.toString().toIntOrNull()
                            ?: if (type == "ftp") 21 else 80
                        val o = JSONObject()
                        o.put("type", type); o.put("host", host); o.put("port", port)
                        o.put("user", v.findViewById<TextView>(R.id.inUser).text.toString())
                        o.put("pass", v.findViewById<TextView>(R.id.inPass).text.toString())
                        if (host.isNotEmpty()) open(o, host)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .show()
    }

    private fun open(o: JSONObject, title: String) {
        startActivity(Intent(this, RemoteBrowserActivity::class.java)
            .putExtra(RemoteBrowserActivity.EXTRA_CONN, o.toString())
            .putExtra(RemoteBrowserActivity.EXTRA_TITLE, title))
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "再検索")
        menu.add(0, 2, 0, "手動接続")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            1 -> {
                discover()
                true
            }
            2 -> {
                manualDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private inner class NetAdapter : RecyclerView.Adapter<NetVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            NetVH(layoutInflater.inflate(R.layout.item_file, parent, false))

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(h: NetVH, position: Int) {
            val r = rows[position]
            h.icon.setImageResource(
                when (r[0]) {
                    "ftp" -> R.drawable.ic_remote
                    "webdav" -> R.drawable.ic_cloud
                    else -> R.drawable.ic_network
                }
            )
            h.name.text = r[1]
            h.sub.text = "${r[0].uppercase()}:${r[2]}"
            h.check.visibility = View.GONE
            h.itemView.setOnClickListener { openRow(r) }
        }
    }
}

private class NetVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: android.widget.ImageView = v.findViewById(R.id.icon)
    val name: TextView = v.findViewById(R.id.name)
    val sub: TextView = v.findViewById(R.id.sub)
    val check: View = v.findViewById(R.id.check)
}