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

    /** 内容が変わるたびに増える。ログ画面の自動更新判定用（件数が同じでも進捗％の書き換えを拾う）。 */
    @Volatile var version: Long = 0
        private set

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
        version++
        persist()
    }

    /**
     * 転送進捗％は行を増やさず、同じファイル・同じ向きの進捗行をその場で書き換える。
     * ログ画面を開いたままでも％がそのまま更新される（開き直し不要）。
     */
    @Synchronized
    fun progress(text: String) {
        val key = text.replace(Regex("""\d+%$"""), "")
        for (i in items.indices.reversed()) {
            val e = items[i]
            if (e.cat == "転送" && Regex("""\d+%$""").containsMatchIn(e.msg) &&
                e.msg.replace(Regex("""\d+%$"""), "") == key
            ) {
                items[i] = Entry(System.currentTimeMillis(), e.cat, text)
                version++
                persist()
                return
            }
        }
        add("転送", text)
    }

    @Synchronized
    fun entries(): List<Entry> = items.toList().reversed()

    @Synchronized
    fun clear() {
        items.clear()
        version++
        persist()
    }

    private fun persist() {
        val ctx = appCtx ?: return
        val raw = items.joinToString(NL) { "${it.at}$SEP${it.cat}$SEP${it.msg}" }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, raw).apply()
    }
}
