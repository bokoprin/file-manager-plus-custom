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