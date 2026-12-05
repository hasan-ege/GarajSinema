package com.garaj.sinema

import android.content.Context
import java.io.File
import java.io.InputStream

data class Channel(val name: String, val group: String, val url: String)

/** IPTV kanal listesi: indirme, ayrıştırma ve telefonda saklama. */
object Channels {
    private var cache: List<Channel>? = null

    fun get(context: Context): List<Channel> {
        cache?.let { return it }
        val f = file(context)
        val list = if (!f.exists()) emptyList() else f.readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size == 3) Channel(p[1], p[0], p[2]) else null
        }
        cache = list
        return list
    }

    fun save(context: Context, list: List<Channel>) {
        file(context).bufferedWriter().use { w ->
            list.forEach { w.write("${clean(it.group)}\t${clean(it.name)}\t${clean(it.url)}\n") }
        }
        cache = list
        groupCache = null
    }

    // --- Araba ekranı için: gruplar, arama ---

    private var groupCache: List<Pair<String, IntArray>>? = null

    /** Gruplar listedeki ilk görünme sırasıyla; her biri kanal sıra numaralarıyla. */
    fun groups(context: Context): List<Pair<String, IntArray>> {
        groupCache?.let { return it }
        val map = LinkedHashMap<String, ArrayList<Int>>()
        get(context).forEachIndexed { i, ch -> map.getOrPut(ch.group) { ArrayList() }.add(i) }
        val out = map.map { (g, idx) -> g to idx.toIntArray() }
        groupCache = out
        return out
    }

    fun search(context: Context, query: String, limit: Int): List<Int> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        val all = get(context)
        for (i in all.indices) {
            if (all[i].name.contains(q, ignoreCase = true)) {
                out.add(i)
                if (out.size >= limit) break
            }
        }
        return out
    }

    fun indexOfUrl(context: Context, url: String): Int = get(context).indexOfFirst { it.url == url }

    /** M3U / M3U Plus listesini ayrıştırır. */
    fun parse(input: InputStream): List<Channel> {
        val out = ArrayList<Channel>()
        var name: String? = null
        var group = ""
        input.bufferedReader().forEachLine { raw ->
            val line = raw.trim()
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                name = titleOf(line)
                group = GROUP.find(line)?.groupValues?.get(1)?.trim().orEmpty()
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                val n = name
                if (n != null) out.add(Channel(n.ifEmpty { line }, group.ifEmpty { "Diğer" }, line))
                name = null
            }
        }
        return out
    }

    /** #EXTINF satırında tırnak dışındaki ilk virgülden sonrası kanal adıdır. */
    private fun titleOf(line: String): String {
        var inQuote = false
        for (i in line.indices) {
            when (line[i]) {
                '"' -> inQuote = !inQuote
                ',' -> if (!inQuote) return line.substring(i + 1).trim()
            }
        }
        return ""
    }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
    private fun file(context: Context) = File(context.filesDir, "channels.tsv")
    private val GROUP = Regex("group-title=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
}
