package com.shinsuke.filemanager

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object Conns {
    private const val KEY = "conns"

    private fun sp(ctx: Context) = ctx.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    fun all(ctx: Context): JSONArray =
        try {
            JSONArray(sp(ctx).getString(KEY, "[]"))
        } catch (t: Throwable) {
            JSONArray()
        }

    fun ofKinds(ctx: Context, kinds: List<String>): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val a = all(ctx)
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("type") in kinds) out.add(o)
        }
        return out
    }

    fun add(ctx: Context, type: String, host: String, port: Int, user: String, pass: String) {
        val a = all(ctx)
        val o = JSONObject()
        o.put("type", type)
        o.put("host", host)
        o.put("port", port)
        o.put("user", user)
        o.put("pass", pass)
        a.put(o)
        sp(ctx).edit().putString(KEY, a.toString()).apply()
    }

    fun remove(ctx: Context, target: JSONObject) {
        val a = all(ctx)
        val ts = target.toString()
        for (i in 0 until a.length()) {
            if (a.getJSONObject(i).toString() == ts) {
                a.remove(i)
                break
            }
        }
        sp(ctx).edit().putString(KEY, a.toString()).apply()
    }

    fun countOf(ctx: Context, kinds: List<String>): Int = ofKinds(ctx, kinds).size
}