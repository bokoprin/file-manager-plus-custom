package com.shinsuke.filemanager

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_arrow_back)
        supportActionBar?.title = getString(R.string.settings)

        val themeValue = findViewById<TextView>(R.id.themeValue)
        fun refreshTheme() {
            themeValue.text = when (Prefs.theme) {
                1 -> "ライト"
                2 -> "ダーク"
                else -> "システム"
            }
        }
        refreshTheme()
        findViewById<android.view.View>(R.id.rowTheme).setOnClickListener {
            val items = arrayOf("システム", "ライト", "ダーク")
            AlertDialog.Builder(this)
                .setTitle("テーマ")
                .setItems(items) { _, which ->
                    Prefs.theme = which
                    App.applyTheme(which)
                    refreshTheme()
                    recreate()
                }
                .show()
        }

        val swHidden = findViewById<SwitchCompat>(R.id.switchHidden)
        swHidden.isChecked = Prefs.showHidden
        swHidden.setOnCheckedChangeListener { _, v -> Prefs.showHidden = v }

        val swConfirm = findViewById<SwitchCompat>(R.id.switchConfirm)
        swConfirm.isChecked = Prefs.confirmDelete
        swConfirm.setOnCheckedChangeListener { _, v -> Prefs.confirmDelete = v }

        val cacheSizeValue = findViewById<TextView>(R.id.cacheSizeValue)
        fun refreshCacheSize() {
            cacheSizeValue.text = Util.formatSize(FmCore.thumbCacheBytes())
        }
        refreshCacheSize()
        findViewById<android.view.View>(R.id.rowClearCache).setOnClickListener {
            val sizeText = Util.formatSize(FmCore.thumbCacheBytes())
            AlertDialog.Builder(this)
                .setTitle("サムネイルキャッシュを削除")
                .setMessage("保存されているサムネイルキャッシュ ($sizeText) をすべて削除しますか？")
                .setPositiveButton(R.string.ok) { _, _ ->
                    ThumbEngine.clearAllCaches()
                    refreshCacheSize()
                    Util.toast(this, "キャッシュを削除しました")
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}