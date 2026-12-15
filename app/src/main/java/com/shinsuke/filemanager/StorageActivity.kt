package com.shinsuke.filemanager

import android.app.usage.StorageStatsManager
import android.os.Bundle
import android.os.StatFs
import android.os.Process
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StorageActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_storage)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        supportActionBar?.title = getString(R.string.storage_analysis)

        val header = findViewById<TextView>(R.id.header)
        val totalBar = findViewById<ProgressBar>(R.id.totalBar)
        val legend = findViewById<TextView>(R.id.legend)
        val rowsBox = findViewById<LinearLayout>(R.id.rows)

        lifecycleScope.launch {
            val st = withContext(Dispatchers.IO) {
                val s = StatFs(Util.extRoot.path)
                longArrayOf(s.totalBytes, s.freeBytes)
            }
            val total = st[0]
            val free = st[1]
            val used = total - free
            val pct = if (total > 0) used * 100 / total else 0

            val img = withContext(Dispatchers.IO) {
                Media.aggregate(this@StorageActivity, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null, null)
            }
            val aud = withContext(Dispatchers.IO) {
                Media.aggregate(this@StorageActivity, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null, null)
            }
            val vid = withContext(Dispatchers.IO) {
                Media.aggregate(this@StorageActivity, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null, null)
            }
            val docSel = Media.docSelection()
            val doc = withContext(Dispatchers.IO) {
                Media.aggregate(this@StorageActivity, MediaStore.Files.getContentUri("external"), docSel.first, docSel.second)
            }
            val appBytes = withContext(Dispatchers.IO) {
                var bytes = 0L
                val ss = getSystemService(StorageStatsManager::class.java)
                val uuid = getSystemService(StorageManager::class.java).getUuidForPath(Util.extRoot)
                packageManager.getInstalledApplications(0).forEach { ai ->
                    bytes += try {
                        val s = ss?.queryStatsForPackage(uuid, ai.packageName, Process.myUserHandle())
                        if (s != null) s.appBytes + s.dataBytes else java.io.File(ai.sourceDir).length()
                    } catch (t: Throwable) {
                        try { java.io.File(ai.sourceDir).length() } catch (_: Throwable) { 0L }
                    }
                }
                bytes
            }
            val known = (img?.get(1) ?: 0) + (aud?.get(1) ?: 0) + (vid?.get(1) ?: 0) +
                (doc?.get(1) ?: 0) + appBytes
            val other = (used - known).coerceAtLeast(0)

            header.text = "${Util.formatSize(used)} / ${Util.formatSize(total)}  (${pct}%)"
            totalBar.progress = pct.toInt()
            legend.text = "${getString(R.string.used)}: ${Util.formatSize(used)}　${getString(R.string.free)}: ${Util.formatSize(free)}"

            addRow(rowsBox, getString(R.string.images), img?.get(1) ?: 0, img?.get(0) ?: 0, used)
            addRow(rowsBox, getString(R.string.audio), aud?.get(1) ?: 0, aud?.get(0) ?: 0, used)
            addRow(rowsBox, getString(R.string.video), vid?.get(1) ?: 0, vid?.get(0) ?: 0, used)
            addRow(rowsBox, getString(R.string.documents), doc?.get(1) ?: 0, doc?.get(0) ?: 0, used)
            addRow(rowsBox, getString(R.string.apps), appBytes, 0, used)
            addRow(rowsBox, "その他", other, 0, used)
        }
    }

    private fun addRow(box: LinearLayout, label: String, size: Long, count: Long, used: Long) {
        val v = layoutInflater.inflate(R.layout.item_stat, box, false)
        v.findViewById<TextView>(R.id.label).text =
            if (count > 0) "$label (${count})" else label
        v.findViewById<TextView>(R.id.sizeText).text = Util.formatSize(size)
        v.findViewById<ProgressBar>(R.id.bar).progress =
            if (used > 0) (size * 100 / used).toInt() else 0
        box.addView(v)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}