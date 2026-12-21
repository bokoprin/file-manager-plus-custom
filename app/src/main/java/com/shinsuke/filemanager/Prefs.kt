package com.shinsuke.filemanager

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val F = "prefs"
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences(F, Context.MODE_PRIVATE)
    }

    var theme: Int
        get() = sp.getInt("theme", 0)
        set(v) { sp.edit().putInt("theme", v).apply() }

    var showHidden: Boolean
        get() = sp.getBoolean("hidden", false)
        set(v) { sp.edit().putBoolean("hidden", v).apply() }

    var confirmDelete: Boolean
        get() = sp.getBoolean("confirm", true)
        set(v) { sp.edit().putBoolean("confirm", v).apply() }

    var sortKey: Int
        get() = sp.getInt("sortkey", SortKey.NAME)
        set(v) { sp.edit().putInt("sortkey", v).apply() }

    var sortAsc: Boolean
        get() = sp.getBoolean("sortasc", true)
        set(v) { sp.edit().putBoolean("sortasc", v).apply() }

    var mediaViewMode: Int
        get() = sp.getInt("media_view_mode", 1)
        set(v) { sp.edit().putInt("media_view_mode", v).apply() }

    var hideFileName: Boolean
        get() = sp.getBoolean("hide_file_name", false)
        set(v) { sp.edit().putBoolean("hide_file_name", v).apply() }

    var mediaSortKey: Int
        get() = sp.getInt("media_sort_key", 2)
        set(v) { sp.edit().putInt("media_sort_key", v).apply() }

    var mediaSortAsc: Boolean
        get() = sp.getBoolean("media_sort_asc", false)
        set(v) { sp.edit().putBoolean("media_sort_asc", v).apply() }

    var applyAllFolders: Boolean
        get() = sp.getBoolean("apply_all_folders", true)
        set(v) { sp.edit().putBoolean("apply_all_folders", v).apply() }

    var mediaGridSpan: Int
        get() = sp.getInt("media_grid_span", 4).coerceIn(2, 11)
        set(v) { sp.edit().putInt("media_grid_span", v.coerceIn(2, 11)).apply() }

    var showDateHeaders: Boolean
        get() = sp.getBoolean("show_date_headers", false)
        set(v) { sp.edit().putBoolean("show_date_headers", v).apply() }

    var appsSortKey: Int
        get() = sp.getInt("apps_sort_key", 0)
        set(v) { sp.edit().putInt("apps_sort_key", v).apply() }

    var appsSortAsc: Boolean
        get() = sp.getBoolean("apps_sort_asc", true)
        set(v) { sp.edit().putBoolean("apps_sort_asc", v).apply() }

    var viewerScrubSpeed: Int
        get() = sp.getInt("viewer_scrub_speed", 1).coerceIn(1, 5)
        set(v) { sp.edit().putInt("viewer_scrub_speed", v.coerceIn(1, 5)).apply() }

    /** 0: fit-center auto (white/black), 1: fit-center black, 2: fit-center white, 3: center-crop */
    var wallpaperBgMode: Int
        get() = sp.getInt("wallpaper_bg_mode", 0).coerceIn(0, 3)
        set(v) { sp.edit().putInt("wallpaper_bg_mode", v.coerceIn(0, 3)).apply() }

    fun favorites(ctx: Context): MutableSet<String> =
        HashSet(ctx.getSharedPreferences(F, Context.MODE_PRIVATE).getStringSet("favs", emptySet()) ?: emptySet())

    fun addFavorite(ctx: Context, path: String) {
        val s = favorites(ctx); s.add(path); setFavorites(ctx, s)
    }

    fun removeFavorite(ctx: Context, path: String) {
        val s = favorites(ctx); s.remove(path); setFavorites(ctx, s)
    }

    private fun setFavorites(ctx: Context, set: Set<String>) {
        sp.edit().putStringSet("favs", HashSet(set)).apply()
    }
}