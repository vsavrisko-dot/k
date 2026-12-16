package com.example.aikeyboard

import android.content.Context

/** Словник для підказок і автовиправлення (слова впорядковані за частотою). */
class Dict(lines: List<String>, private val alphabet: String) {
    private val rank = HashMap<String, Int>(lines.size * 2)
    private val sorted: Array<String>
    @Volatile private var user: Set<String> = emptySet()

    init {
        lines.forEachIndexed { i, w -> if (!rank.containsKey(w)) rank[w] = i }
        sorted = rank.keys.sorted().toTypedArray()
    }

    fun setUserWords(w: Set<String>) { user = w }

    fun known(w: String) = rank.containsKey(w) || user.contains(w)

    /** Найчастіші продовження слова. */
    fun complete(prefix: String, n: Int): List<String> {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (sorted[m] < prefix) lo = m + 1 else hi = m
        }
        val out = ArrayList<String>()
        var i = lo
        while (i < sorted.size && sorted[i].startsWith(prefix)) {
            if (sorted[i] != prefix) out += sorted[i]
            i++
        }
        return out.sortedBy { rank[it] }.take(n)
    }

    /** Слова на відстані одна правка (видалення, перестановка, заміна, вставка). */
    fun corrections(w: String, n: Int): List<String> {
        val cands = HashSet<String>()
        for (i in 0..w.length) {
            if (i < w.length) cands += w.removeRange(i, i + 1)
            if (i < w.length - 1) cands += w.substring(0, i) + w[i + 1] + w[i] + w.substring(i + 2)
            for (ch in alphabet) {
                if (i < w.length) cands += w.substring(0, i) + ch + w.substring(i + 1)
                cands += w.substring(0, i) + ch + w.substring(i)
            }
        }
        return cands.filter { rank.containsKey(it) }.sortedBy { rank[it] }.take(n)
    }

    companion object {
        fun load(ctx: Context, asset: String, alphabet: String): Dict {
            val lines = ctx.assets.open(asset).bufferedReader().use { it.readLines() }
            return Dict(lines.filter { it.isNotBlank() }, alphabet)
        }
    }
}
