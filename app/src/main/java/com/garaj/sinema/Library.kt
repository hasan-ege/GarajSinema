package com.garaj.sinema

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject

/** Oynatılabilir her şey: IPTV kanalı, YouTube videosu ya da telefondaki dosya. */
data class Media(
    val kind: String,          // "ch" | "yt" | "file"
    val title: String,
    val sub: String,
    val ref: String,           // kanal/dosya adresi ya da YouTube linki
    val thumb: String? = null,
    /** Akış isteğine eklenecek HTTP başlıkları (Stremio eklentileri için). */
    val headers: Map<String, String> = emptyMap(),
    /** Kalıcı kimlik (Stremio: "stremio|tür|dizi|bölüm"); yoksa adres kullanılır. */
    val id: String? = null,
) {
    /** "Kaldığın yerden devam" kaydının anahtarı: akış adresi değişse de aynı kalır. */
    val key: String get() = id ?: ref

    fun toJson(): JSONObject = JSONObject()
        .put("k", kind).put("t", title).put("s", sub).put("r", ref).put("i", thumb ?: "")
        .put("h", JSONObject(headers))
        .put("id", id ?: "")

    companion object {
        const val CHANNEL = "ch"
        const val YOUTUBE = "yt"
        const val FILE = "file"
        const val WEB = "web"
        const val MIRROR = "mirror"
        const val STREAM = "stream"

        fun fromJson(o: JSONObject) = Media(
            o.optString("k"), o.optString("t"), o.optString("s"), o.optString("r"),
            o.optString("i").ifEmpty { null },
            o.optJSONObject("h")?.let { h -> h.keys().asSequence().associateWith { h.optString(it) } }.orEmpty(),
            o.optString("id").ifEmpty { null },
        )

        fun channel(c: Channel) = Media(CHANNEL, c.name, c.group, c.url)
        fun youtube(v: YouTube.Video) = Media(
            YOUTUBE, v.title,
            listOf(v.channel, if (v.live) "CANLI" else YouTube.duration(v.seconds)).filter { it.isNotEmpty() }.joinToString(" · "),
            v.url, v.thumb,
        )
    }
}

/** Favoriler, son izlenenler ve telefondaki videolar. */
object Library {
    private const val MAX_RECENT = 30

    fun favorites(c: Context): List<Media> = read(c, "fav")
    fun recents(c: Context): List<Media> = read(c, "recent")

    fun isFavorite(c: Context, m: Media) = favorites(c).any { it.ref == m.ref }

    /** Favoriye ekler ya da çıkarır; yeni durumu döndürür. */
    fun toggleFavorite(c: Context, m: Media): Boolean {
        val list = favorites(c).toMutableList()
        val had = list.removeAll { it.ref == m.ref }
        if (!had) list.add(0, m)
        write(c, "fav", list)
        return !had
    }

    fun addRecent(c: Context, m: Media) {
        val list = recents(c).filter { it.ref != m.ref }.toMutableList()
        list.add(0, m)
        write(c, "recent", list.take(MAX_RECENT))
    }

    // --- Kaldığın yerden devam ---

    /** [stream]: o sırada kullanılan akışın adı (dizide aynı kaynağı otomatik seçmek için). */
    data class Progress(val pos: Long, val dur: Long, val at: Long, val stream: String) {
        val finished get() = dur > 0 && pos >= dur - 60_000
        val fraction get() = if (dur > 0) pos.toFloat() / dur else 0f
    }

    private fun progressPrefs(c: Context) = c.getSharedPreferences("progress", Context.MODE_PRIVATE)

    fun saveProgress(c: Context, key: String, pos: Long, dur: Long, stream: String) {
        val v = "$pos|$dur|${System.currentTimeMillis()}|${stream.replace('|', ' ')}"
        val p = progressPrefs(c)
        p.edit().putString(key, v).apply()
        // Çok birikmesin: en eski kayıtları at.
        if (p.all.size > 400) {
            val old = p.all.mapNotNull { (k, raw) -> parse(raw as? String)?.let { k to it.at } }
                .sortedBy { it.second }.take(100)
            p.edit().apply { old.forEach { remove(it.first) } }.apply()
        }
    }

    fun progress(c: Context, key: String): Progress? = parse(progressPrefs(c).getString(key, null))

    /** Anahtarı [prefix] ile başlayan tüm kayıtlar (ör. bir dizinin bölümleri). */
    fun progressWithPrefix(c: Context, prefix: String): Map<String, Progress> =
        progressPrefs(c).all.filterKeys { it.startsWith(prefix) }
            .mapNotNull { (k, v) -> parse(v as? String)?.let { k to it } }.toMap()

    private fun parse(raw: String?): Progress? {
        val p = raw?.split('|', limit = 4) ?: return null
        if (p.size < 3) return null
        return Progress(p[0].toLongOrNull() ?: return null, p[1].toLongOrNull() ?: 0, p[2].toLongOrNull() ?: 0, p.getOrElse(3) { "" })
    }

    fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** Liste satırı için kısa durum: "İzlendi" / "Kaldı 12:34 / 23:52". */
    fun progressText(c: Context, key: String): String? {
        val p = progress(c, key) ?: return null
        return when {
            p.finished -> "✓ İzlendi"
            p.pos > 30_000 -> "▶ ${fmt(p.pos)} / ${fmt(p.dur)}"
            else -> null
        }
    }

    // --- Ana menüye sabitlenen web siteleri ---
    fun pinned(c: Context): List<Media> = read(c, "pins")
    fun isPinned(c: Context, url: String) = pinned(c).any { it.ref == url }

    /** [icon]: site simgesinin kaydedildiği dosya (varsa). */
    fun pin(c: Context, title: String, url: String, icon: String?) {
        val list = pinned(c).filter { it.ref != url }.toMutableList()
        list.add(Media(Media.WEB, title.ifBlank { android.net.Uri.parse(url).host.orEmpty() }, "", url, icon))
        write(c, "pins", list.take(8))
    }

    fun unpin(c: Context, url: String) = write(c, "pins", pinned(c).filter { it.ref != url })

    /** Tarayıcı geçmişi: (sayfa başlığı, adres), en yeni önce. */
    fun webHistory(c: Context): List<Pair<String, String>> = read(c, "web").map { it.title to it.ref }

    fun addWebHistory(c: Context, title: String, url: String) {
        if (url.startsWith("about:")) return
        val list = read(c, "web").filter { it.ref != url }.toMutableList()
        list.add(0, Media(Media.WEB, title, "", url))
        write(c, "web", list.take(20))
    }

    private fun read(c: Context, key: String): List<Media> {
        val raw = prefs(c).getString(key, null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map { Media.fromJson(a.getJSONObject(it)) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun write(c: Context, key: String, list: List<Media>) {
        val a = JSONArray()
        list.forEach { a.put(it.toJson()) }
        prefs(c).edit().putString(key, a.toString()).apply()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("library", Context.MODE_PRIVATE)

    // --- Telefondaki videolar ---

    val videoPermission: String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    fun canReadVideos(c: Context) =
        c.checkSelfPermission(videoPermission) == PackageManager.PERMISSION_GRANTED

    /** En yeni videolar önce. İzin yoksa boş liste döner. */
    fun phoneVideos(c: Context, limit: Int = 300): List<Media> {
        if (!canReadVideos(c)) return emptyList()
        val out = ArrayList<Media>()
        val cols = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        )
        val base: Uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        c.contentResolver.query(base, cols, null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")?.use { cur ->
            while (cur.moveToNext() && out.size < limit) {
                val id = cur.getLong(0)
                val name = cur.getString(1).orEmpty().substringBeforeLast('.')
                val secs = cur.getLong(2) / 1000
                val folder = cur.getString(3).orEmpty()
                val uri = ContentUris.withAppendedId(base, id).toString()
                val sub = listOf(folder, YouTube.duration(secs)).filter { it.isNotEmpty() }.joinToString(" · ")
                out.add(Media(Media.FILE, name.ifEmpty { "Video" }, sub, uri, uri))
            }
        }
        return out
    }
}
