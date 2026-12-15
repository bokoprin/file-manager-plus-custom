package com.shinsuke.filemanager

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject

class RemoteActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_KIND = "kind" // "cloud" | "remote"
    }

    private var kind = "remote"
    private val items = ArrayList<JSONObject>()
    private lateinit var adapter: ConnAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apps)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        kind = intent.getStringExtra(EXTRA_KIND) ?: "remote"
        supportActionBar?.title = if (kind == "cloud") getString(R.string.cloud) else getString(R.string.remote)
        val rec = findViewById<RecyclerView>(R.id.list)
        rec.layoutManager = LinearLayoutManager(this)
        adapter = ConnAdapter()
        rec.adapter = adapter
        reload()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun reload() {
        items.clear()
        items.addAll(Conns.ofKinds(this, if (kind == "cloud") listOf("webdav") else listOf("ftp")))
        adapter.notifyDataSetChanged()
    }

    private fun addDialog() {
        val type = if (kind == "cloud") "webdav" else "ftp"
        val views = buildInputs()
        AlertDialog.Builder(this)
            .setTitle(if (kind == "cloud") "クラウド追加 (WebDAV)" else "リモート追加 (FTP)")
            .setView(views)
            .setPositiveButton(R.string.ok) { _, _ ->
                val host = views.findViewById<TextView>(R.id.inHost).text.toString().trim()
                val port = views.findViewById<TextView>(R.id.inPort).text.toString().toIntOrNull()
                    ?: if (type == "ftp") 21 else 80
                val user = views.findViewById<TextView>(R.id.inUser).text.toString()
                val pass = views.findViewById<TextView>(R.id.inPass).text.toString()
                if (host.isNotEmpty()) {
                    Conns.add(this, type, host, port, user, pass)
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun buildInputs(): View {
        val v = layoutInflater.inflate(R.layout.dialog_conn, null)
        return v
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, R.string.add_conn).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) {
            addDialog()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun openConn(o: JSONObject) {
        startActivity(Intent(this, RemoteBrowserActivity::class.java)
            .putExtra(RemoteBrowserActivity.EXTRA_CONN, o.toString())
            .putExtra(RemoteBrowserActivity.EXTRA_TITLE, o.optString("host")))
    }

    private fun deleteConn(o: JSONObject) {
        AlertDialog.Builder(this)
            .setTitle(o.optString("host"))
            .setMessage("削除しますか？")
            .setPositiveButton(R.string.ok) { _, _ ->
                Conns.remove(this, o)
                reload()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private inner class ConnAdapter : RecyclerView.Adapter<ConnVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ConnVH(layoutInflater.inflate(R.layout.item_file, parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: ConnVH, position: Int) {
            val o = items[position]
            h.icon.setImageResource(if (o.optString("type") == "webdav") R.drawable.ic_cloud else R.drawable.ic_remote)
            h.name.text = o.optString("host")
            h.sub.text = "${o.optString("type").uppercase()} ・ ${o.optString("user")}"
            h.check.visibility = View.GONE
            h.itemView.setOnClickListener { openConn(o) }
            h.itemView.setOnLongClickListener { deleteConn(o); true }
        }
    }
}

private class ConnVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: android.widget.ImageView = v.findViewById(R.id.icon)
    val name: TextView = v.findViewById(R.id.name)
    val sub: TextView = v.findViewById(R.id.sub)
    val check: View = v.findViewById(R.id.check)
}