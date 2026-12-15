package com.shinsuke.filemanager

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class FileBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_MODE = "mode"
        const val MODE_NORMAL = 0
        const val MODE_PICK = 1
        const val MODE_TRASH = 2
        const val MODE_FAVS = 3
        const val RESULT_PATH = "res_path"
    }

    private var mode = MODE_NORMAL
    private var startDir: File = Util.extRoot
    private var currentDir: File = Util.extRoot
    private val selected = LinkedHashMap<String, Node>()
    private var actionMode: ActionMode? = null
    private var searchJob: Job? = null
    private var pendingMove = false
    private var fullList: List<Node> = emptyList()
    private var query = ""
    private lateinit var adapter: FileAdapter

    private val pickLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { r ->
        if (r.resultCode == RESULT_OK) {
            val p = r.data?.getStringExtra(RESULT_PATH)
            if (p != null) {
                val dst = File(p)
                val files = selected.values.map { it.file }
                val move = pendingMove
                selected.clear()
                actionMode?.finish()
                runTransfer(move, files, dst)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        mode = intent.getIntExtra(EXTRA_MODE, MODE_NORMAL)
        startDir = when (mode) {
            MODE_TRASH -> FileOps.trashDir()
            else -> File(intent.getStringExtra(EXTRA_PATH) ?: Util.extRoot.absolutePath)
        }
        currentDir = startDir
        val rec = findViewById<RecyclerView>(R.id.list)
        rec.layoutManager = LinearLayoutManager(this)
        adapter = FileAdapter()
        rec.adapter = adapter
        findViewById<FastScrollerView>(R.id.fastScroller).attach(rec) { pos ->
            val list = adapter.currentList
            val n = list.getOrNull(pos) ?: return@attach ""
            val top = when (Prefs.sortKey) {
                SortKey.MTIME -> Util.formatYearMonth(n.mtime)
                SortKey.SIZE -> if (n.isDir) "フォルダ" else Util.formatSize(n.size)
                else -> n.name.take(1).uppercase()
            }
            if (top.isNotEmpty()) "$top\n${pos + 1} / ${list.size}" else "${pos + 1} / ${list.size}"
        }
        if (mode == MODE_PICK) {
            val btn = findViewById<View>(R.id.btnPickHere)
            btn.visibility = View.VISIBLE
            btn.setOnClickListener {
                setResult(RESULT_OK, Intent().putExtra(RESULT_PATH, currentDir.absolutePath))
                finish()
            }
        }
        load(startDir)
    }

    private fun load(dir: File) {
        currentDir = dir
        supportActionBar?.title = when (mode) {
            MODE_PICK -> getString(R.string.select_folder)
            else -> dir.name.ifEmpty { getString(R.string.app_name) }
        }
        supportActionBar?.subtitle = dir.absolutePath
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        lifecycleScope.launch {
            val items = when (mode) {
                MODE_FAVS -> withContext(Dispatchers.IO) {
                    Prefs.favorites(this@FileBrowserActivity).sorted().map { Node(File(it)) }
                }
                else -> {
                    val c = DirCache.get(dir.absolutePath)
                    if (c != null) c
                    else listDirAsync(dir, Prefs.showHidden, Prefs.sortKey, Prefs.sortAsc)
                        .also { DirCache.put(dir.absolutePath, it) }
                }
            }
            fullList = items
            applyQuery()
        }
    }

    private fun applyQuery() {
        val filtered = if (query.isEmpty()) fullList
        else fullList.filter { it.name.contains(query, true) }
        adapter.submitList(filtered)
        findViewById<View>(R.id.empty).visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun reload() {
        DirCache.invalidate(currentDir.absolutePath)
        load(currentDir)
    }

    private fun onClickNode(n: Node) {
        if (actionMode != null) {
            if (selected.containsKey(n.path)) selected.remove(n.path) else selected[n.path] = n
            if (selected.isEmpty()) {
                actionMode?.finish()
            } else {
                actionMode?.title = "${selected.size}件"
                actionMode?.invalidate()
                adapter.notifyDataSetChanged()
            }
            return
        }
        when (mode) {
            MODE_PICK -> {
                if (n.isDir) load(n.file)
            }
            MODE_FAVS -> {
                if (n.isDir) openBrowser(n.path, MODE_NORMAL)
                else Util.openFile(this, n.file)
            }
            else -> {
                if (n.isDir) load(n.file)
                else if (Util.isImageFile(n.file)) {
                    val imgs = adapter.currentList.filter { Util.isImageFile(it.file) }
                    ViewerSession.items.clear()
                    imgs.forEach {
                        ViewerSession.items.add(
                            ViewerItem(-1L, it.name, it.path, null, it.size, it.mtime, Util.mimeFor(it.file))
                        )
                    }
                    ViewerSession.startIndex = imgs.indexOfFirst { it.path == n.path }.coerceAtLeast(0)
                    startActivity(Intent(this, ImageViewerActivity::class.java))
                } else Util.openFile(this, n.file)
            }
        }
    }

    private fun openBrowser(path: String, m: Int) {
        startActivity(Intent(this, FileBrowserActivity::class.java)
            .putExtra(EXTRA_PATH, path)
            .putExtra(EXTRA_MODE, m))
    }

    private fun startSelection(n: Node) {
        if (actionMode == null) actionMode = startSupportActionMode(actionCb)
        selected[n.path] = n
        adapter.notifyDataSetChanged()
        actionMode?.title = "${selected.size}件"
    }

    private val actionCb = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menuInflater.inflate(R.menu.menu_browser_action, menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            val single = selected.size == 1
            val trash = this@FileBrowserActivity.mode == MODE_TRASH
            val first = selected.values.firstOrNull()
            menu.findItem(R.id.act_copy).isVisible = !trash
            menu.findItem(R.id.act_move).isVisible = !trash
            menu.findItem(R.id.act_zip).isVisible = !trash
            menu.findItem(R.id.act_share).isVisible = !trash
            menu.findItem(R.id.act_rename).isVisible = !trash && single
            menu.findItem(R.id.act_fav).isVisible = !trash && single
            menu.findItem(R.id.act_unzip).isVisible =
                !trash && single && first != null && first.file.extension.equals("zip", true)
            menu.findItem(R.id.act_info).isVisible = single
            menu.findItem(R.id.act_restore).isVisible = trash
            menu.findItem(R.id.act_delete).setTitle(
                if (trash) R.string.delete_permanently else R.string.delete
            )
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val files = selected.values.map { it.file }
            val single = selected.values.firstOrNull()
            val isTrashMode = this@FileBrowserActivity.mode == MODE_TRASH
            when (item.itemId) {
                R.id.act_copy -> {
                    pendingMove = false
                    pickLauncher.launch(Intent(this@FileBrowserActivity, FileBrowserActivity::class.java)
                        .putExtra(EXTRA_MODE, MODE_PICK))
                }
                R.id.act_move -> {
                    pendingMove = true
                    pickLauncher.launch(Intent(this@FileBrowserActivity, FileBrowserActivity::class.java)
                        .putExtra(EXTRA_MODE, MODE_PICK))
                }
                R.id.act_zip -> {
                    if (files.isNotEmpty()) {
                        val f = files.first()
                        var dest = File(f.parentFile ?: Util.extRoot, f.name + ".zip")
                        var i = 1
                        while (dest.exists()) {
                            dest = File(f.parentFile ?: Util.extRoot, f.name + "($i).zip")
                            i++
                        }
                        runZip(files, dest)
                    }
                }
                R.id.act_unzip -> {
                    if (single != null) runUnzip(single.file)
                }
                R.id.act_rename -> {
                    if (single != null) renameDialog(single)
                }
                R.id.act_fav -> {
                    if (single != null) {
                        val favs = Prefs.favorites(this@FileBrowserActivity)
                        if (favs.contains(single.path)) {
                            Prefs.removeFavorite(this@FileBrowserActivity, single.path)
                            Util.toast(this@FileBrowserActivity, "お気に入りを解除しました")
                        } else {
                            Prefs.addFavorite(this@FileBrowserActivity, single.path)
                            Util.toast(this@FileBrowserActivity, "お気に入りに追加しました")
                        }
                    }
                }
                R.id.act_share -> {
                    if (files.size == 1) shareFile(files.first())
                    else if (files.size > 1) shareFiles(files)
                }
                R.id.act_delete -> {
                    if (isTrashMode) {
                        confirmDelete("完全に削除しますか？この操作は取り消せません。") {
                            lifecycleScope.launch {
                                FileOps.deletePermanent(files)
                                DirCache.invalidate(FileOps.trashDir().absolutePath)
                                reload()
                            }
                        }
                    } else {
                        if (Prefs.confirmDelete) {
                            confirmDelete("ごみ箱へ移動しますか？") { doDeleteToTrash(files) }
                        } else doDeleteToTrash(files)
                    }
                }
                R.id.act_restore -> {
                    if (files.isNotEmpty()) {
                        lifecycleScope.launch {
                            var allOk = true
                            for (f in files) {
                                if (!FileOps.restore(f.name)) allOk = false
                            }
                            Util.toast(this@FileBrowserActivity, if (allOk) "復元しました" else "一部復元失敗")
                            reload()
                        }
                    }
                }
                R.id.act_info -> {
                    if (single != null) infoDialog(single)
                }
            }
            mode.finish()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            selected.clear()
            adapter.notifyDataSetChanged()
        }
    }

    private fun doDeleteToTrash(files: List<File>) {
        lifecycleScope.launch {
            val ok = FileOps.deleteToTrash(files)
            Util.toast(this@FileBrowserActivity, if (ok) "ごみ箱へ移動しました" else "削除失敗")
            DirCache.clear()
            reload()
        }
    }

    private fun runOnIo(block: () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) { block() }
    }

    private fun runTransfer(move: Boolean, files: List<File>, dst: File) {
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        val pb = view.findViewById<ProgressBar>(R.id.pb)
        val tv = view.findViewById<TextView>(R.id.tv)
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (move) R.string.move else R.string.copy)
            .setView(view)
            .setNegativeButton(R.string.cancel) { d, _ -> d.dismiss() }
            .setCancelable(false)
            .create()
        var opJob: Job? = null
        dlg.setOnShowListener {
            // nothing
        }
        dlg.show()
        opJob = lifecycleScope.launch {
            val upd: (Int, Int) -> Unit = { c, t ->
                runOnUiThread {
                    pb.max = t
                    pb.progress = c
                    tv.text = "$c / $t"
                }
            }
            val ok = if (move) FileOps.move(files, dst, upd) else FileOps.copy(files, dst, upd)
            DirCache.clear()
            dlg.dismiss()
            Util.toast(this@FileBrowserActivity, if (ok) "完了しました" else "一部のファイルでエラー")
            reload()
        }
        dlg.setOnCancelListener { opJob?.cancel() }
    }

    private fun runZip(files: List<File>, dest: File) {
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        val pb = view.findViewById<ProgressBar>(R.id.pb)
        val tv = view.findViewById<TextView>(R.id.tv)
        val dlg = AlertDialog.Builder(this).setTitle(R.string.zip).setView(view)
            .setNegativeButton(R.string.cancel, null).setCancelable(false).create()
        dlg.show()
        lifecycleScope.launch {
            val ok = FileOps.zip(files, dest) { c, t ->
                runOnUiThread {
                    pb.max = t
                    pb.progress = c
                    tv.text = "$c / $t"
                }
            }
            dlg.dismiss()
            Util.toast(this@FileBrowserActivity, if (ok) "圧縮しました" else "圧縮失敗")
            reload()
        }
    }

    private fun runUnzip(zip: File) {
        val view = layoutInflater.inflate(R.layout.dialog_progress, null)
        val pb = view.findViewById<ProgressBar>(R.id.pb)
        val tv = view.findViewById<TextView>(R.id.tv)
        val dlg = AlertDialog.Builder(this).setTitle(R.string.unzip).setView(view)
            .setNegativeButton(R.string.cancel, null).setCancelable(false).create()
        dlg.show()
        lifecycleScope.launch {
            val dir = File(zip.parentFile ?: Util.extRoot, zip.nameWithoutExtension + "_unzip")
            dir.mkdirs()
            val ok = FileOps.unzip(zip, dir) { c, t ->
                runOnUiThread {
                    pb.max = t
                    pb.progress = c
                    tv.text = "$c / $t"
                }
            }
            dlg.dismiss()
            Util.toast(this@FileBrowserActivity, if (ok) "展開しました: ${dir.name}" else "展開失敗")
            reload()
        }
    }

    private fun shareFile(f: File) {
        try {
            val uri = FileProvider.getUriForFile(this, packageName + ".fileprovider", f)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = Util.mimeFor(f)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, null))
        } catch (t: Throwable) {
            Util.toast(this, "共有できません")
        }
    }

    private fun confirmDelete(msg: String, onOk: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(R.string.confirm_delete)
            .setMessage(msg)
            .setPositiveButton(R.string.ok) { _, _ -> onOk() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun shareFiles(files: List<File>) {
        try {
            val uris = ArrayList<android.net.Uri>()
            for (f in files) {
                if (!f.isDirectory) {
                    uris.add(FileProvider.getUriForFile(this, packageName + ".fileprovider", f))
                }
            }
            if (uris.isEmpty()) {
                Util.toast(this, "フォルダは共有できません")
                return
            }
            val i = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, null))
        } catch (t: Throwable) {
            Util.toast(this, "共有できません")
        }
    }

    private fun isInvalidName(name: String): Boolean =
        name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\')

    private fun renameDialog(n: Node) {
        val input = android.widget.EditText(this)
        input.setText(n.name)
        input.setSelection(n.name.length)
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val newName = input.text.toString().trim()
                if (isInvalidName(newName)) {
                    Util.toast(this, "使用できないファイル名です")
                } else if (newName != n.name) {
                    val target = File(n.file.parentFile, newName)
                    if (target.exists()) Util.toast(this, "同名のファイルが存在します")
                    else if (FmCore.rename(n.file.absolutePath, target.absolutePath)) {
                        DirCache.invalidate((n.file.parentFile ?: Util.extRoot).absolutePath)
                        reload()
                    } else Util.toast(this, "名前変更に失敗")
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun newFolderDialog() {
        val input = android.widget.EditText(this)
        input.setText("新規フォルダ")
        AlertDialog.Builder(this)
            .setTitle(R.string.new_folder)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (isInvalidName(name)) {
                    Util.toast(this, "使用できないフォルダ名です")
                } else {
                    val f = File(currentDir, name)
                    if (f.exists()) Util.toast(this, "同名のフォルダが存在します")
                    else if (FmCore.mkdir(f.absolutePath)) {
                        DirCache.invalidate(currentDir.absolutePath)
                        reload()
                    } else Util.toast(this, "作成失敗")
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun infoDialog(n: Node) {
        val f = n.file
        val msg = StringBuilder()
        msg.append("名前: ").append(f.name).append('\n')
        msg.append("パス: ").append(f.absolutePath).append('\n')
        msg.append("種類: ").append(if (f.isDirectory) "フォルダ" else Util.mimeFor(f)).append('\n')
        if (!f.isDirectory) msg.append("サイズ: ").append(Util.formatSize(f.length())).append('\n')
        msg.append("更新: ").append(Util.formatTime(f.lastModified()))
        AlertDialog.Builder(this)
            .setTitle(R.string.info)
            .setMessage(msg.toString())
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun sortDialog() {
        val items = arrayOf("名前", "サイズ", "更新日")
        AlertDialog.Builder(this)
            .setTitle(R.string.sort)
            .setItems(items) { _, which ->
                Prefs.sortKey = which
                AlertDialog.Builder(this)
                    .setTitle("順序")
                    .setItems(arrayOf("昇順", "降順")) { _, d ->
                        Prefs.sortAsc = d == 0
                        DirCache.clear()
                        load(currentDir)
                    }
                    .show()
            }
            .show()
    }

    private fun recursiveSearch(q: String) {
        searchJob?.cancel()
        val sp = findViewById<TextView>(R.id.searchProgress)
        sp.visibility = View.VISIBLE
        sp.text = "検索中..."
        searchJob = lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                val raw = FmCore.search(currentDir.absolutePath, q, 3000)
                FmCore.parseEntries(raw).mapNotNull { f ->
                    if (f.size < 4) return@mapNotNull null
                    val file = File(FmCore.unesc(f[1]))
                    Node(file, file.isDirectory, f[2].toLongOrNull() ?: 0L, f[3].toLongOrNull() ?: 0L)
                }
            }
            fullList = out
            adapter.submitList(out)
            sp.text = "${out.size}件"
            sp.postDelayed({ sp.visibility = View.GONE }, 1200)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_browser, menu)
        val sv = menu.findItem(R.id.browser_search).actionView as SearchView
        sv.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?): Boolean {
                if (!q.isNullOrBlank()) recursiveSearch(q)
                return true
            }

            override fun onQueryTextChange(q: String?): Boolean {
                query = q ?: ""
                applyQuery()
                return true
            }
        })
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.browser_hidden).isChecked = Prefs.showHidden
        menu.findItem(R.id.browser_emptytrash).isVisible = mode == MODE_TRASH
        menu.findItem(R.id.browser_newfolder).isVisible = mode == MODE_NORMAL
        menu.findItem(R.id.browser_sort).isVisible = mode == MODE_NORMAL
        menu.findItem(R.id.browser_search).isVisible = mode != MODE_PICK
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                if (actionMode != null) actionMode?.finish()
                else if (currentDir.absolutePath != startDir.absolutePath) {
                    load(currentDir.parentFile ?: startDir)
                } else finish()
                true
            }
            R.id.browser_sort -> {
                sortDialog()
                true
            }
            R.id.browser_newfolder -> {
                newFolderDialog()
                true
            }
            R.id.browser_hidden -> {
                Prefs.showHidden = !Prefs.showHidden
                DirCache.clear()
                load(currentDir)
                true
            }
            R.id.browser_selectall -> {
                selected.clear()
                adapter.currentList.forEach { selected[it.path] = it }
                if (actionMode == null) actionMode = startSupportActionMode(actionCb)
                actionMode?.title = "${selected.size}件"
                adapter.notifyDataSetChanged()
                true
            }
            R.id.browser_emptytrash -> {
                confirmDelete("ごみ箱を空にしますか？") {
                    lifecycleScope.launch {
                        FileOps.emptyTrash()
                        DirCache.invalidate(FileOps.trashDir().absolutePath)
                        reload()
                        Util.toast(this@FileBrowserActivity, "空にしました")
                    }
                }
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onBackPressed() {
        if (actionMode != null) {
            actionMode?.finish()
        } else if (currentDir.absolutePath != startDir.absolutePath) {
            load(currentDir.parentFile ?: startDir)
        } else {
            super.onBackPressed()
        }
    }

    private inner class FileAdapter : androidx.recyclerview.widget.ListAdapter<Node, FileVH>(
        object : androidx.recyclerview.widget.DiffUtil.ItemCallback<Node>() {
            override fun areItemsTheSame(a: Node, b: Node) = a.path == b.path
            override fun areContentsTheSame(a: Node, b: Node) =
                a.size == b.size && a.mtime == b.mtime && a.isDir == b.isDir
        }
    ) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            FileVH(layoutInflater.inflate(R.layout.item_file, parent, false))

        override fun onBindViewHolder(h: FileVH, position: Int) {
            val n = getItem(position)
            h.icon.setImageResource(Util.iconFor(n.file))
            h.name.text = n.name
            h.sub.text = if (n.isDir) "フォルダ"
            else "${Util.formatSize(n.size)} ・ ${Util.formatTime(n.mtime)}"
            val isSel = selected.containsKey(n.path)
            h.check.visibility = if (isSel) View.VISIBLE else View.GONE
            h.itemView.setBackgroundColor(
                if (isSel) androidx.core.content.ContextCompat.getColor(this@FileBrowserActivity, R.color.select_bg)
                else 0
            )
            h.itemView.setOnClickListener { onClickNode(n) }
            h.itemView.setOnLongClickListener { startSelection(n); true }
        }
    }
}

private class FileVH(v: View) : RecyclerView.ViewHolder(v) {
    val icon: android.widget.ImageView = v.findViewById(R.id.icon)
    val name: TextView = v.findViewById(R.id.name)
    val sub: TextView = v.findViewById(R.id.sub)
    val check: View = v.findViewById(R.id.check)
}
