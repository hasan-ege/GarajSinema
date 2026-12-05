package com.garaj.sinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stremio eklenti protokolü istemcisi (Stremio'nun eklentilerden veri çekme kısmı).
 * Eklenti = bir manifest.json adresi; katalog, bilgi (meta) ve akış (stream) uçları HTTP/JSON'dur.
 * Ağ çağrıları ana iş parçacığında yapılmamalıdır.
 */
object Stremio {
    /** Stremio'nun resmi film/dizi bilgi eklentisi (akış içermez). */
    const val CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    data class Res(val name: String, val types: List<String>?, val idPrefixes: List<String>?)

    data class Catalog(
        val type: String, val id: String, val name: String,
        val searchable: Boolean, val searchOnly: Boolean,
    )

    data class Addon(
        val url: String, val base: String, val id: String, val name: String,
        val types: List<String>, val idPrefixes: List<String>?,
        val resources: List<Res>, val catalogs: List<Catalog>,
    ) {
        fun supports(resource: String, type: String, id: String): Boolean {
            val r = resources.firstOrNull { it.name == resource } ?: return false
            val types = r.types ?: this.types
            val prefixes = r.idPrefixes ?: idPrefixes
            return type in types && (prefixes.isNullOrEmpty() || prefixes.any { id.startsWith(it) })
        }
    }

    data class Item(val id: String, val type: String, val name: String, val poster: String?, val info: String)
    data class Video(val id: String, val title: String, val season: Int, val episode: Int)
    data class Stream(
        val addon: String, val name: String, val title: String,
        val url: String?, val ytId: String?, val infoHash: String?, val externalUrl: String?,
        val headers: Map<String, String>,
    ) {
        val playable get() = url != null || ytId != null
    }

    private val cache = ConcurrentHashMap<String, Addon>()
    private val pool = Executors.newFixedThreadPool(6)

    /** Kısa süreli önbellek: dizi bölümleri (büyük, yavaş) ve akış listeleri. */
    private class Timed<T>(val value: T, val at: Long = System.currentTimeMillis())
    private val videoCache = ConcurrentHashMap<String, Timed<List<Video>>>()
    private val streamCache = ConcurrentHashMap<String, Timed<List<Stream>>>()
    private const val VIDEO_TTL = 30 * 60_000L
    private const val STREAM_TTL = 5 * 60_000L

    // --- Kurulu eklentiler ---

    private fun prefs(c: Context) = c.getSharedPreferences("stremio", Context.MODE_PRIVATE)

    fun urls(c: Context): List<String> {
        val raw = prefs(c).getString("addons", null) ?: return listOf(CINEMETA)
        val a = JSONArray(raw)
        return (0 until a.length()).map { a.getString(it) }
    }

    private fun saveUrls(c: Context, list: List<String>) =
        prefs(c).edit().putString("addons", JSONArray(list.distinct()).toString()).apply()

    fun normalize(input: String): String {
        var u = input.trim()
        if (u.startsWith("stremio://")) u = "https://" + u.removePrefix("stremio://")
        if (!u.startsWith("http")) u = "https://$u"
        if (!u.substringBefore('?').endsWith("manifest.json")) u = u.trimEnd('/') + "/manifest.json"
        return u
    }

    /** Eklentiyi doğrular ve ekler. Ağ isteği yapar. */
    fun add(c: Context, input: String): Addon {
        val url = normalize(input)
        val addon = load(c, url, fresh = true)
        saveUrls(c, urls(c) + url)
        return addon
    }

    fun remove(c: Context, url: String) {
        saveUrls(c, urls(c).filter { it != url })
        cache.remove(url)
    }

    /** Kurulu eklentilerin manifestleri (önbellekli; ağ yoksa son kaydedilen). */
    fun addons(c: Context): List<Addon> {
        val urls = urls(c)
        val jobs = urls.map { u -> pool.submit(Callable { try { load(c, u, fresh = false) } catch (_: Exception) { null } }) }
        return jobs.mapNotNull { try { it.get(20, TimeUnit.SECONDS) } catch (_: Exception) { null } }
    }

    private fun load(c: Context, url: String, fresh: Boolean): Addon {
        if (!fresh) cache[url]?.let { return it }
        // Uygulama yeni açıldıysa: diskteki son manifesti hemen kullan, arka planda tazele.
        if (!fresh) prefs(c).getString("m:$url", null)?.let { saved ->
            val a = parseManifest(url, JSONObject(saved))
            cache[url] = a
            pool.execute { try { load(c, url, fresh = true) } catch (_: Exception) {} }
            return a
        }
        val json = try {
            get(url).also { prefs(c).edit().putString("m:$url", it.toString()).apply() }
        } catch (e: Exception) {
            if (fresh) throw e
            prefs(c).getString("m:$url", null)?.let { JSONObject(it) } ?: throw e
        }
        return parseManifest(url, json).also { cache[url] = it }
    }

    private fun parseManifest(url: String, m: JSONObject): Addon {
        val types = m.optJSONArray("types").strings()
        val resources = ArrayList<Res>()
        m.optJSONArray("resources")?.let { arr ->
            for (i in 0 until arr.length()) {
                when (val r = arr.get(i)) {
                    is String -> resources.add(Res(r, null, null))
                    is JSONObject -> resources.add(Res(
                        r.optString("name"),
                        r.optJSONArray("types")?.strings(),
                        r.optJSONArray("idPrefixes")?.strings(),
                    ))
                }
            }
        }
        val catalogs = ArrayList<Catalog>()
        m.optJSONArray("catalogs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                var searchable = o.optJSONArray("extraSupported").strings().contains("search")
                var searchOnly = o.optJSONArray("extraRequired").strings().contains("search")
                o.optJSONArray("extra")?.let { ex ->
                    for (k in 0 until ex.length()) {
                        val e = ex.getJSONObject(k)
                        if (e.optString("name") == "search") {
                            searchable = true
                            if (e.optBoolean("isRequired")) searchOnly = true
                        } else if (e.optBoolean("isRequired")) {
                            searchOnly = true // başka zorunlu filtre (ör. tür) ister: düz liste olarak gösterme
                        }
                    }
                }
                catalogs.add(Catalog(o.optString("type"), o.optString("id"),
                    o.optString("name").ifBlank { o.optString("id") }, searchable, searchOnly))
            }
        }
        return Addon(
            url = url,
            base = url.substringBefore('?').removeSuffix("/manifest.json"),
            id = m.optString("id"),
            name = m.optString("name").ifBlank { m.optString("id") },
            types = types,
            idPrefixes = m.optJSONArray("idPrefixes")?.strings(),
            resources = resources,
            catalogs = catalogs,
        )
    }

    // --- Katalog, bilgi, akış ---

    fun catalog(a: Addon, cat: Catalog, search: String? = null, skip: Int = 0): List<Item> {
        val extra = listOfNotNull(
            search?.let { "search=" + enc(it) },
            if (skip > 0) "skip=$skip" else null,
        ).joinToString("&")
        val path = "${a.base}/catalog/${enc(cat.type)}/${enc(cat.id)}" + (if (extra.isNotEmpty()) "/$extra" else "") + ".json"
        val metas = get(path).optJSONArray("metas") ?: return emptyList()
        return (0 until metas.length()).map { i ->
            val o = metas.getJSONObject(i)
            Item(
                id = o.optString("id"),
                type = o.optString("type").ifBlank { cat.type },
                name = o.optString("name"),
                poster = o.optString("poster").ifBlank { null },
                info = listOf(o.optString("releaseInfo"), o.optString("imdbRating").let { if (it.isNotBlank()) "★ $it" else "" })
                    .filter { it.isNotBlank() }.joinToString(" · "),
            )
        }.filter { it.id.isNotBlank() && it.name.isNotBlank() }
    }

    /** Dizinin bölümleri (sezon/bölüm sırasıyla). Film için boş liste döner. */
    fun videos(c: Context, type: String, id: String): List<Video> {
        val key = "$type/$id"
        videoCache[key]?.takeIf { System.currentTimeMillis() - it.at < VIDEO_TTL }?.let { return it.value }
        return fetchVideos(c, type, id).also { videoCache[key] = Timed(it) }
    }

    private fun fetchVideos(c: Context, type: String, id: String): List<Video> {
        val a = addons(c).firstOrNull { it.supports("meta", type, id) } ?: return emptyList()
        val meta = get("${a.base}/meta/${enc(type)}/${enc(id)}.json").optJSONObject("meta") ?: return emptyList()
        val arr = meta.optJSONArray("videos") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val v = arr.getJSONObject(i)
            Video(
                id = v.optString("id"),
                title = v.optString("title").ifBlank { v.optString("name") },
                season = v.optInt("season", 0),
                episode = v.optInt("episode", v.optInt("number", 0)),
            )
        }.filter { it.id.isNotBlank() }
            .sortedWith(compareBy<Video>({ if (it.season == 0) Int.MAX_VALUE else it.season }, { it.episode }))
    }

    /** Tüm uygun eklentilerden akışlar (paralel). Eklenti hataları atlanır. */
    fun streams(c: Context, type: String, id: String): List<Stream> {
        val key = "$type/$id"
        streamCache[key]?.takeIf { System.currentTimeMillis() - it.at < STREAM_TTL }?.let { return it.value }
        return fetchStreams(c, type, id).also { if (it.isNotEmpty()) streamCache[key] = Timed(it) }
    }

    /** Tüm aranabilir kataloglarda aynı anda arar. */
    fun search(c: Context, q: String): List<Item> {
        val jobs = addons(c).flatMap { a ->
            a.catalogs.filter { it.searchable }.map { cat ->
                pool.submit(Callable { try { catalog(a, cat, search = q) } catch (_: Exception) { emptyList() } })
            }
        }
        return jobs.flatMap { try { it.get(20, TimeUnit.SECONDS) } catch (_: Exception) { emptyList() } }
            .distinctBy { it.type + it.id }
    }

    private fun fetchStreams(c: Context, type: String, id: String): List<Stream> {
        val jobs = addons(c).filter { it.supports("stream", type, id) }.map { a ->
            pool.submit(Callable {
                try {
                    val arr = get("${a.base}/stream/${enc(type)}/${enc(id)}.json").optJSONArray("streams")
                    if (arr == null) emptyList() else (0 until arr.length()).map { parseStream(a, arr.getJSONObject(it)) }
                } catch (_: Exception) {
                    emptyList()
                }
            })
        }
        return jobs.flatMap { try { it.get(25, TimeUnit.SECONDS) } catch (_: Exception) { emptyList() } }
            .sortedByDescending { it.playable }
    }

    private fun parseStream(a: Addon, o: JSONObject): Stream {
        val headers = HashMap<String, String>()
        o.optJSONObject("behaviorHints")?.optJSONObject("proxyHeaders")?.optJSONObject("request")?.let { h ->
            h.keys().forEach { headers[it] = h.optString(it) }
        }
        val url = o.optString("url").takeIf { it.startsWith("http") }
        return Stream(
            addon = a.name,
            name = o.optString("name").ifBlank { a.name }.replace('\n', ' '),
            title = (o.optString("title").ifBlank { o.optString("description") }).replace("\n", " · "),
            url = url,
            ytId = o.optString("ytId").ifBlank { null },
            infoHash = o.optString("infoHash").ifBlank { null },
            externalUrl = o.optString("externalUrl").ifBlank { null },
            headers = headers,
        )
    }

    private fun get(url: String): JSONObject {
        val req = okhttp3.Request.Builder().url(url).header("Accept", "application/json").build()
        YouTube.http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) error("HTTP ${r.code}")
            return JSONObject(r.body?.string().orEmpty())
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

    fun typeName(t: String) = when (t) {
        "movie" -> "Film"
        "series" -> "Dizi"
        "channel" -> "Kanal"
        "tv" -> "TV"
        else -> t
    }
}
