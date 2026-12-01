package com.pluteus.syncalarm

import android.content.Context

/**
 * この端末のログ（転送・読み込み・エラー）。最新200件をメモリと
 * SharedPreferences に保持する。PWA版の ulog と同じ考え方。
 */
object LogStore {
    data class Entry(val at: Long, val cat: String, val msg: String)

    private const val PREFS = "app_log"
    private const val KEY = "entries"
    private const val MAX = 200
    private const val SEP = "\t"
    private const val NL = "\n"

    private var appCtx: Context? = null
    private val items = mutableListOf<Entry>()
    private var loaded = false

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        if (loaded) return
        loaded = true
        val raw = appCtx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString(KEY, "") ?: ""
        if (raw.isNotEmpty()) {
            for (line in raw.split(NL)) {
                val p = line.split(SEP, limit = 3)
                if (p.size == 3) {
                    val at = p[0].toLongOrNull() ?: continue
                    items.add(Entry(at, p[1], p[2]))
                }
            }
        }
    }

    @Synchronized
    fun add(cat: String, msg: String) {
        items.add(Entry(System.currentTimeMillis(), cat, msg.replace(SEP, " ").replace(NL, " ")))
        while (items.size > MAX) items.removeAt(0)
        persist()
    }

    @Synchronized
    fun entries(): List<Entry> = items.toList().reversed()

    @Synchronized
    fun clear() {
        items.clear()
        persist()
    }

    private fun persist() {
        val ctx = appCtx ?: return
        val raw = items.joinToString(NL) { "${it.at}$SEP${it.cat}$SEP${it.msg}" }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, raw).apply()
    }
}
