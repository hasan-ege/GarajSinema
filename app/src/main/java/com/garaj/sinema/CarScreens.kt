package com.garaj.sinema

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.versioning.CarAppApiLevels
import androidx.core.graphics.drawable.IconCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// ---------------------------------------------------------------------------
// Ortak yardımcılar
// ---------------------------------------------------------------------------

private val main = Handler(Looper.getMainLooper())
private val bg = Executors.newFixedThreadPool(2)

/** İşi arka planda yapar, sonucu ana iş parçacığında verir. */
private fun <T> Screen.async(work: () -> T, done: (Result<T>) -> Unit) {
    bg.execute {
        val r = runCatching(work)
        main.post { done(r) }
    }
}

private val iconCache = HashMap<String, CarIcon>()

/**
 * İkonu resim olarak gönder. Kaynak numarasıyla (createWithResource) gönderince Android Auto,
 * uygulama güncellendikten sonra eski kaynak tablosunu kullanıp yanlış ikon gösteriyordu.
 */
private fun CarContext.icon(res: Int, tint: CarColor? = null): CarIcon {
    val key = "$res|${tint != null}"
    iconCache[key]?.let { return it }
    val d = androidx.core.content.ContextCompat.getDrawable(this, res)!!.mutate()
    if (tint != null) d.setTint(android.graphics.Color.rgb(255, 202, 40))
    val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    d.setBounds(0, 0, 64, 64)
    d.draw(android.graphics.Canvas(bmp))
    return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build().also { iconCache[key] = it }
}

private fun action(title: String, onClick: () -> Unit): Action =
    Action.Builder().setTitle(title).setOnClickListener { onClick() }.build()

private fun CarContext.action(title: String?, res: Int, onClick: () -> Unit): Action =
    Action.Builder().apply { title?.let { setTitle(it) } }
        .setIcon(icon(res))
        .setOnClickListener { onClick() }
        .build()

/** Araba ekranının izin verdiği satır sayısı (sürüşte genelde 6, park halinde daha fazla). */
private fun CarContext.listLimit(): Int = try {
    if (carAppApiLevel >= CarAppApiLevels.LEVEL_2) {
        getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST).coerceIn(6, 100)
    } else 6
} catch (_: Exception) {
    6
}

/** Bir ekranı telefonun kendi ekranında açar (araba ekranında açmak yasak). */
internal fun openOnPhone(ctx: android.content.Context, intent: android.content.Intent): Boolean = try {
    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    val opts = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY)
    ctx.applicationContext.startActivity(intent, opts.toBundle())
    true
} catch (e: Exception) {
    android.util.Log.w("GarajCar", "telefonda açılamadı: $intent", e)
    false
}

private fun Screen.openOnPhone(intent: android.content.Intent) = openOnPhone(carContext, intent)

/** Oynatıcı ekranını açar (zaten açıksa üstüne yenisini koymaz). */
private fun Screen.openPlayer() {
    if (screenManager.top !is PlayerScreen) screenManager.push(PlayerScreen(carContext))
}

private fun Screen.play(m: Media) {
    PlayerBus.play(carContext, m)
    openPlayer()
}

/** Küçük resimler: YouTube kapakları ve telefon video kareleri. */
private object Thumbs {
    private val cache = LruCache<String, CarIcon>(300)
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val pool = Executors.newFixedThreadPool(4)

    fun get(key: String?): CarIcon? = key?.let { cache.get(it) }

    fun load(ctx: CarContext, keys: List<String>, done: () -> Unit) {
        val todo = keys.distinct().filter { cache.get(it) == null && pending.add(it) }
        if (todo.isEmpty()) return
        val left = AtomicInteger(todo.size)
        for (k in todo) pool.execute {
            try {
                decode(ctx, k)?.let { cache.put(k, CarIcon.Builder(IconCompat.createWithBitmap(it)).build()) }
            } catch (_: Exception) {
            } finally {
                pending.remove(k)
                if (left.decrementAndGet() == 0) main.post(done)
            }
        }
    }

    /** Araca giden resim en fazla bu genişlikte: liste resmi ekranda ~80 dp, fazlası boşa trafik. */
    private const val MAX_W = 120

    /** TMDB "original" (binlerce px) yerine küçük boyutu iste. */
    private fun smaller(url: String): String =
        url.replace(Regex("""(image\.tmdb\.org/t/p/)(original|w\d{3,4})/"""), "$1w185/")

    private fun decode(ctx: CarContext, key: String): Bitmap? {
        val raw = if (key.startsWith("content:")) {
            if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(Uri.parse(key), Size(240, 135), null) else null
        } else {
            val req = okhttp3.Request.Builder().url(smaller(key)).build()
            val bytes = YouTube.http.newCall(req).execute().use { it.body?.bytes() } ?: return null
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var sample = 1
            while (o.outWidth / (sample * 2) >= MAX_W) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        if (raw.width <= MAX_W) return raw
        val h = raw.height * MAX_W / raw.width
        return Bitmap.createScaledBitmap(raw, MAX_W, h, true).also { if (it !== raw) raw.recycle() }
    }
}

/** Media satırı: küçük resim (varsa), başlık, alt bilgi. */
private fun Screen.mediaRow(m: Media, playing: Boolean = false, onClick: () -> Unit = { play(m) }): Row {
    val placeholder = when (m.kind) {
        Media.YOUTUBE -> R.drawable.ic_youtube
        Media.FILE -> R.drawable.ic_video
        Media.STREAM -> R.drawable.ic_movie
        Media.WEB -> R.drawable.ic_search
        else -> R.drawable.ic_tv
    }
    val thumb = Thumbs.get(m.thumb)
    val b = Row.Builder()
        .setTitle(m.title.ifBlank { "—" })
        .setOnClickListener { onClick() }
    val prog = if (playing) null else Library.progressText(carContext, m.key)
    val sub = listOfNotNull(if (playing) "▶ Oynatılıyor" else prog, m.sub.ifBlank { null }).joinToString(" · ")
    if (sub.isNotEmpty()) b.addText(sub)
    if (thumb != null) b.setImage(thumb, Row.IMAGE_TYPE_LARGE)
    else b.setImage(carContext.icon(placeholder), if (m.thumb != null) Row.IMAGE_TYPE_LARGE else Row.IMAGE_TYPE_ICON)
    return b.build()
}

/** Uzun listeleri sayfalara böler: "◀ Önceki" / "Sonraki ▶" satırlarıyla. */
private class Pager(private val screen: Screen) {
    var page = 0

    fun <T> build(items: List<T>, empty: String, row: (T) -> Row): ItemList {
        val list = ItemList.Builder().setNoItemsMessage(empty)
        val limit = screen.carContext.listLimit()
        if (items.size <= limit) {
            items.forEach { list.addItem(row(it)) }
            return list.build()
        }
        val per = limit - 2
        val pages = (items.size + per - 1) / per
        page = page.coerceIn(0, pages - 1)
        if (page > 0) list.addItem(nav("◀ Önceki sayfa", "Sayfa $page / $pages", R.drawable.ic_chevron_left) { page-- })
        items.subList(page * per, minOf(items.size, (page + 1) * per)).forEach { list.addItem(row(it)) }
        if (page < pages - 1) list.addItem(nav("Sonraki sayfa ▶", "Sayfa ${page + 2} / $pages", R.drawable.ic_chevron_right) { page++ })
        return list.build()
    }

    fun <T> visible(items: List<T>): List<T> {
        val limit = screen.carContext.listLimit()
        if (items.size <= limit) return items
        val per = limit - 2
        val from = (page * per).coerceAtMost(items.size)
        return items.subList(from, minOf(items.size, from + per))
    }

    private fun nav(title: String, text: String, res: Int, move: () -> Unit) = Row.Builder()
        .setTitle(title).addText(text)
        .setImage(screen.carContext.icon(res))
        .setOnClickListener { move(); screen.invalidate() }
        .build()
}

// ---------------------------------------------------------------------------
// Ana menü
// ---------------------------------------------------------------------------

class HomeScreen(carContext: CarContext) : Screen(carContext) {
    private var shownRef: String? = null
    private val watcher: (NowPlaying?) -> Unit = { n ->
        if (n?.media?.ref != shownRef) invalidate()
    }

    init {
        PlayerBus.watch(watcher)
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) = PlayerBus.unwatch(watcher)
        })
    }

    override fun onGetTemplate(): Template {
        val now = PlayerBus.now
        shownRef = now?.media?.ref
        val items = ItemList.Builder()
        if (now != null) {
            items.addItem(tile("Şimdi oynatılan", now.media.title, R.drawable.ic_now) { openPlayer() })
        }
        items.addItem(tile("IP TV", null, R.drawable.ic_tv) { screenManager.push(IptvScreen(carContext)) })
        items.addItem(tile("Stremio", null, R.drawable.ic_movie) { screenManager.push(StremioScreen(carContext)) })
        items.addItem(tile("YouTube", null, R.drawable.ic_youtube) {
            PlayerBus.send(carContext, Cmd.Url("https://m.youtube.com"))
            openPlayer()
        })
        items.addItem(tile("Web", null, R.drawable.ic_search) { screenManager.push(BrowserScreen(carContext)) })
        items.addItem(tile("Favoriler", null, R.drawable.ic_star) {
            screenManager.push(MediaListScreen(carContext, "Favoriler", "Henüz favori yok. Oynatırken videoya dokunup ☆ simgesine basın.") { Library.favorites(it) })
        })
        items.addItem(tile("Son izlenen", null, R.drawable.ic_history) {
            screenManager.push(MediaListScreen(carContext, "Son izlenenler", "Henüz bir şey izlenmedi.") { Library.recents(it) })
        })
        items.addItem(tile("Videolarım", null, R.drawable.ic_video) { screenManager.push(PhoneVideosScreen(carContext)) })
        items.addItem(tile("Yansıt", if (Mirror.active) "Açık" else null, R.drawable.ic_cast) { mirrorThen(null) })
        // Ana menüye sabitlenen web siteleri
        Library.pinned(carContext).forEach { site ->
            val icon = site.thumb?.let { path ->
                BitmapFactory.decodeFile(path)?.let { CarIcon.Builder(IconCompat.createWithBitmap(it)).build() }
            } ?: carContext.icon(R.drawable.ic_search)
            items.addItem(GridItem.Builder()
                .setTitle(site.title.ifBlank { "Site" })
                .setImage(icon, GridItem.IMAGE_TYPE_ICON)
                .setOnClickListener {
                    PlayerBus.send(carContext, Cmd.Url(site.ref))
                    openPlayer()
                }
                .build())
        }

        return GridTemplate.Builder()
            .setTitle("Garaj Sinema")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(items.build())
            .build()
    }

    /** Telefon ekranını yansıt; [pkg] verilirse izin sonrası o uygulama telefonda açılır. */
    private fun mirrorThen(pkg: String?) {
        if (!Mirror.active) {
            val ok = Mirror.request(carContext, pkg)
            CarToast.makeText(carContext,
                if (ok) "Telefonda izin verin" + (if (pkg != null) "; uygulama açılıp arabaya yansıyacak" else "")
                else "Telefonda Garaj Sinema → \"Telefon ekranını arabaya yansıt\"a basın",
                CarToast.LENGTH_LONG).show()
        } else if (pkg != null) {
            carContext.packageManager.getLaunchIntentForPackage(pkg)?.let { openOnPhone(it) }
        }
        openPlayer()
    }

    private fun channelsText(): String {
        val f = java.io.File(carContext.filesDir, "channels.tsv")
        return if (f.exists() && f.length() > 0) "Kanallar ve gruplar" else "Telefondan hesap ekleyin"
    }

    private fun tile(title: String, text: String?, res: Int, onClick: () -> Unit): GridItem =
        GridItem.Builder()
            .setTitle(title)
            .apply { text?.let { setText(it) } }
            .setImage(carContext.icon(res), GridItem.IMAGE_TYPE_ICON)
            .setOnClickListener { onClick() }
            .build()
}

// ---------------------------------------------------------------------------
// IP TV: gruplar → kanallar, kanal arama
// ---------------------------------------------------------------------------

class IptvScreen(carContext: CarContext) : Screen(carContext) {
    private var groups: List<Pair<String, IntArray>>? = null
    private val pager = Pager(this)

    init {
        async({ Channels.groups(carContext) }) { r ->
            groups = r.getOrDefault(emptyList())
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val g = groups
        val b = ListTemplate.Builder()
            .setTitle("IP TV")
            .setHeaderAction(Action.BACK)
            .setActionStrip(ActionStrip.Builder()
                .addAction(carContext.action("Kanal ara", R.drawable.ic_search) { screenManager.push(ChannelSearchScreen(carContext)) })
                .build())
        if (g == null) return b.setLoading(true).build()
        if (g.isEmpty()) {
            return MessageTemplate.Builder(
                "Kanal listesi yok.\n\nTelefonda Garaj Sinema → IP TV kanalları → Hesap ayarları bölümünden bir kez " +
                    "sunucu bilgilerinizi ya da M3U linkinizi girin."
            ).setTitle("IP TV").setHeaderAction(Action.BACK).setIcon(carContext.icon(R.drawable.ic_tv)).build()
        }
        val list = pager.build(g, "Grup yok") { (name, idx) ->
            Row.Builder()
                .setTitle(name.ifBlank { "Diğer" })
                .addText("${idx.size} kanal")
                .setImage(carContext.icon(R.drawable.ic_folder))
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(ChannelListScreen(carContext, name, idx)) }
                .build()
        }
        return b.setSingleList(list).build()
    }
}

class ChannelListScreen(
    carContext: CarContext,
    private val group: String,
    private val indices: IntArray,
) : Screen(carContext) {
    private val pager = Pager(this)
    private val watcher: (NowPlaying?) -> Unit = { invalidate() }

    init {
        // Açılınca, oynayan kanal bu gruptaysa onun sayfasına git.
        val cur = PlayerBus.currentChannel(carContext)
        val pos = indices.indexOf(cur)
        if (pos >= 0) {
            val per = carContext.listLimit() - 2
            if (indices.size > carContext.listLimit()) pager.page = pos / per
        }
        PlayerBus.watch(watcher)
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) = PlayerBus.unwatch(watcher)
        })
    }

    override fun onGetTemplate(): Template {
        val all = Channels.get(carContext)
        val cur = PlayerBus.currentChannel(carContext)
        val list = pager.build(indices.toList(), "Bu grupta kanal yok") { i ->
            val ch = all[i]
            Row.Builder()
                .setTitle(ch.name.ifBlank { "Kanal ${i + 1}" })
                .apply { if (i == cur) addText("▶ Oynatılıyor") }
                .setImage(carContext.icon(R.drawable.ic_tv))
                .setOnClickListener {
                    PlayerBus.send(carContext, Cmd.Channel(i))
                    openPlayer()
                }
                .build()
        }
        return ListTemplate.Builder()
            .setTitle(group.ifBlank { "Kanallar" })
            .setHeaderAction(Action.BACK)
            .setSingleList(list)
            .build()
    }
}

class ChannelSearchScreen(carContext: CarContext) : Screen(carContext) {
    private var query = ""
    private var results: List<Int>? = null
    private var gen = 0
    private val debounce = Runnable { run() }

    override fun onGetTemplate(): Template {
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {
                query = searchText
                main.removeCallbacks(debounce)
                main.postDelayed(debounce, 350)
            }

            override fun onSearchSubmitted(searchText: String) {
                query = searchText
                main.removeCallbacks(debounce)
                run()
            }
        })
            .setSearchHint("Kanal adı (ör. TRT, spor)")
            .setInitialSearchText(query)
            .setHeaderAction(Action.BACK)
            .setShowKeyboardByDefault(results == null)
        val r = results ?: return b.build()
        val all = Channels.get(carContext)
        val limit = carContext.listLimit()
        val list = ItemList.Builder().setNoItemsMessage("\"$query\" bulunamadı")
        r.take(limit).forEach { i ->
            val ch = all[i]
            list.addItem(Row.Builder()
                .setTitle(ch.name.ifBlank { "Kanal ${i + 1}" })
                .addText(ch.group)
                .setImage(carContext.icon(R.drawable.ic_tv))
                .setOnClickListener {
                    PlayerBus.send(carContext, Cmd.Channel(i))
                    openPlayer()
                }
                .build())
        }
        return b.setItemList(list.build()).build()
    }

    private fun run() {
        val q = query.trim()
        if (q.length < 2) return
        val my = ++gen
        async({ Channels.search(carContext, q, 100) }) { r ->
            if (my != gen) return@async
            results = r.getOrDefault(emptyList())
            invalidate()
        }
    }
}

// ---------------------------------------------------------------------------
// Favoriler / son izlenenler / telefondaki videolar
// ---------------------------------------------------------------------------

class MediaListScreen(
    carContext: CarContext,
    private val title: String,
    private val empty: String,
    private val source: (CarContext) -> List<Media>,
) : Screen(carContext) {
    private val pager = Pager(this)

    override fun onGetTemplate(): Template {
        val items = source(carContext)
        val nowRef = PlayerBus.now?.media?.ref
        val list = pager.build(items, empty) { mediaRow(it, playing = it.ref == nowRef) }
        Thumbs.load(carContext, pager.visible(items).mapNotNull { it.thumb }) { invalidate() }
        return ListTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setSingleList(list)
            .build()
    }
}

class PhoneVideosScreen(carContext: CarContext) : Screen(carContext) {
    private var videos: List<Media>? = null
    private val pager = Pager(this)

    init { reload() }

    private fun reload() {
        if (!Library.canReadVideos(carContext)) return
        async({ Library.phoneVideos(carContext) }) { r ->
            videos = r.getOrDefault(emptyList())
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        if (!Library.canReadVideos(carContext)) {
            return MessageTemplate.Builder("Telefondaki videoları listelemek için bir kez izin vermeniz gerekiyor. " +
                "İzin penceresi telefonun ekranında açılır.")
                .setTitle("Telefondaki videolar")
                .setHeaderAction(Action.BACK)
                .setIcon(carContext.icon(R.drawable.ic_video))
                .addAction(action("Telefonda sor") {
                    // Android, izin penceresini araba ekranında açtırmaz; telefonda açılır.
                    val ok = openOnPhone(android.content.Intent(carContext, MainActivity::class.java))
                    CarToast.makeText(carContext,
                        if (ok) "İzin penceresi telefonda açıldı" else "Telefonda Garaj Sinema'yı açıp izin verin",
                        CarToast.LENGTH_LONG).show()
                })
                .addAction(action("Kontrol et") { reload(); invalidate() })
                .build()
        }
        val v = videos
        val b = ListTemplate.Builder().setTitle("Telefondaki videolar").setHeaderAction(Action.BACK)
        if (v == null) return b.setLoading(true).build()
        val nowRef = PlayerBus.now?.media?.ref
        val list = pager.build(v, "Telefonda video bulunamadı") { mediaRow(it, playing = it.ref == nowRef) }
        Thumbs.load(carContext, pager.visible(v).mapNotNull { it.thumb }) { invalidate() }
        return b.setSingleList(list).build()
    }
}

// ---------------------------------------------------------------------------
// Oynatıcı: video yüzeyi + kumanda düğmeleri
// ---------------------------------------------------------------------------

class PlayerScreen(carContext: CarContext) : Screen(carContext) {
    private var lastKey: String? = null
    private val watcher: (NowPlaying?) -> Unit = { n ->
        val key = "${n?.media?.kind}|${n?.state}|${n?.message}"
        if (key != lastKey) {
            lastKey = key
            invalidate()
        }
    }

    init {
        PlayerBus.watch(watcher)
        PlayerBus.keyboardRequest = { cur ->
            if (screenManager.top === this) screenManager.push(TextInputScreen(carContext, cur))
        }
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                PlayerBus.unwatch(watcher)
                PlayerBus.keyboardRequest = null
            }
        })
    }

    private fun iconAction(res: Int, onClick: () -> Unit): Action =
        Action.Builder().setIcon(carContext.icon(res)).setOnClickListener { onClick() }.build()

    /**
     * Android Auto şeridinde yalnızca ☰ (zorunlu en az bir düğme). Oynatma kontrolleri
     * videonun üstündeki kendi arayüzümüzde (VideoOverlay).
     */
    override fun onGetTemplate(): Template {
        val now = PlayerBus.now
        val kind = now?.media?.kind
        val web = kind == Media.WEB
        val mirror = kind == Media.MIRROR

        val controls = ActionStrip.Builder()
            .addAction(iconAction(R.drawable.ic_menu) { if (web) screenManager.push(WebMenuScreen(carContext)) else screenManager.pop() })
        if (web) controls.addAction(iconAction(R.drawable.ic_chevron_left) { PlayerBus.send(carContext, Cmd.Back) })
        if (mirror) controls.addAction(iconAction(R.drawable.ic_stop) { Mirror.stop() })

        val b = NavigationTemplate.Builder().setActionStrip(controls.build())
        if (web) b.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
        b.setPanModeListener { } // sürükleme olayları (videoda sarma, webde kaydırma)
        when {
            now == null -> b.setNavigationInfo(MessageInfo.Builder("Oynatılan bir şey yok")
                .setText("☰ ile menüye dönün").build())
            now.state == NowPlaying.State.ERROR -> b.setNavigationInfo(MessageInfo.Builder(now.media.title)
                .setText(now.message ?: "Açılamadı").build())
            else -> Unit
        }
        return b.build()
    }
}

/** Tarayıcı menüsü: ekranı kaplayan düğmeler yerine tek liste. */
class WebMenuScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val now = PlayerBus.now?.media
        val url = now?.ref.orEmpty()
        val pinned = url.isNotEmpty() && Library.isPinned(carContext, url)
        val list = ItemList.Builder()
        fun row(title: String, res: Int, text: String? = null, go: () -> Unit) = list.addItem(
            Row.Builder().setTitle(title).apply { text?.let { addText(it) } }
                .setImage(carContext.icon(res)).setOnClickListener(go).build())
        row("Adres / ara", R.drawable.ic_search, url.ifEmpty { null }) {
            screenManager.pop(); screenManager.push(BrowserScreen(carContext, url, openPlayerAfter = false))
        }
        row("Klavye", R.drawable.ic_keyboard, "Sayfadaki yazı kutusuna yaz") {
            screenManager.pop(); screenManager.push(TextInputScreen(carContext, ""))
        }
        row("İleri", R.drawable.ic_chevron_right) { PlayerBus.send(carContext, Cmd.Forward); screenManager.pop() }
        row("Yenile", R.drawable.ic_history) { PlayerBus.send(carContext, Cmd.Reload); screenManager.pop() }
        if (url.isNotEmpty()) {
            row(if (pinned) "Ana menüden kaldır" else "Ana menüye sabitle", if (pinned) R.drawable.ic_star else R.drawable.ic_star_border,
                now?.title) {
                if (pinned) Library.unpin(carContext, url) else PlayerBus.send(carContext, Cmd.PinPage)
                CarToast.makeText(carContext, if (pinned) "Kaldırıldı" else "Ana menüye sabitlendi", CarToast.LENGTH_SHORT).show()
                screenManager.pop()
            }
        }
        row("Ana menü", R.drawable.ic_menu) { screenManager.popToRoot() }
        return ListTemplate.Builder().setTitle(now?.title?.ifBlank { null } ?: "Tarayıcı")
            .setHeaderAction(Action.BACK).setSingleList(list.build()).build()
    }
}

// ---------------------------------------------------------------------------
// Web tarayıcı: adres / arama girişi, yer imleri, geçmiş
// ---------------------------------------------------------------------------

class BrowserScreen(
    carContext: CarContext,
    private var text: String = "",
    private val openPlayerAfter: Boolean = true,
) : Screen(carContext) {

    private val bookmarks = listOf(
        "Google" to "https://www.google.com",
        "YouTube (web)" to "https://m.youtube.com",
        "Vikipedi" to "https://tr.m.wikipedia.org",
        "Hava durumu" to "https://www.google.com/search?q=hava+durumu",
    )

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        val limit = carContext.listLimit()
        val rows = ArrayList<Row>()
        history().forEach { (title, url) ->
            rows.add(Row.Builder().setTitle(title.ifBlank { url }).addText(url)
                .setImage(carContext.icon(R.drawable.ic_history))
                .setOnClickListener { go(url) }.build())
        }
        bookmarks.forEach { (title, url) ->
            rows.add(Row.Builder().setTitle(title).addText(url)
                .setImage(carContext.icon(R.drawable.ic_star))
                .setOnClickListener { go(url) }.build())
        }
        rows.take(limit).forEach { list.addItem(it) }
        return SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) { text = searchText }
            override fun onSearchSubmitted(searchText: String) = go(toUrl(searchText))
        })
            .setSearchHint("Adres ya da arama")
            .setInitialSearchText(text)
            .setHeaderAction(Action.BACK)
            .setShowKeyboardByDefault(true)
            .setItemList(list.build())
            .build()
    }

    private fun toUrl(s: String): String {
        val t = s.trim()
        return when {
            t.isEmpty() -> "https://www.google.com"
            t.startsWith("http://") || t.startsWith("https://") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + java.net.URLEncoder.encode(t, "UTF-8")
        }
    }

    private fun go(url: String) {
        PlayerBus.send(carContext, Cmd.Url(url))
        if (openPlayerAfter) {
            screenManager.pop()
            openPlayer()
        } else {
            screenManager.pop()
        }
    }

    private fun history(): List<Pair<String, String>> = Library.webHistory(carContext)
}

/** Web sayfasındaki yazı kutusu için araba klavyesi. */
class TextInputScreen(carContext: CarContext, private var text: String) : Screen(carContext) {
    override fun onGetTemplate(): Template =
        SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) { text = searchText }
            override fun onSearchSubmitted(searchText: String) {
                PlayerBus.send(carContext, Cmd.TypeText(searchText))
                screenManager.pop()
            }
        })
            .setSearchHint("Yazın ve Enter'a basın")
            .setInitialSearchText(text)
            .setHeaderAction(Action.BACK)
            .setShowKeyboardByDefault(true)
            .build()
}

// ---------------------------------------------------------------------------
// Stremio: eklentilerden katalog → film/dizi → akış
// ---------------------------------------------------------------------------

class StremioScreen(carContext: CarContext) : Screen(carContext) {
    private var addons: List<Stremio.Addon>? = null
    private val pager = Pager(this)

    init { reload() }

    fun reload() {
        addons = null
        async({ Stremio.addons(carContext) }) { r -> addons = r.getOrDefault(emptyList()); invalidate() }
    }

    override fun onGetTemplate(): Template {
        val b = ListTemplate.Builder().setTitle("Stremio").setHeaderAction(Action.BACK)
            .setActionStrip(ActionStrip.Builder()
                .addAction(carContext.action("Ara", R.drawable.ic_search) { screenManager.push(StremioSearchScreen(carContext)) })
                .addAction(carContext.action(null, R.drawable.ic_folder) { // en fazla 1 yazılı düğme
                    screenManager.pushForResult(StremioAddonsScreen(carContext)) { reload() }
                })
                .build())
        val a = addons ?: return b.setLoading(true).build()
        val rows = a.flatMap { addon ->
            addon.catalogs.filter { !it.searchOnly }.map { addon to it }
        }
        val list = pager.build(rows, "Katalog yok. Eklentiler'den bir eklenti ekleyin.") { (addon, cat) ->
            Row.Builder()
                .setTitle("${cat.name} · ${Stremio.typeName(cat.type)}")
                .addText(addon.name)
                .setImage(carContext.icon(if (cat.type == "series") R.drawable.ic_tv else R.drawable.ic_movie))
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(StremioCatalogScreen(carContext, addon, cat)) }
                .build()
        }
        return b.setSingleList(list).build()
    }
}

/** "Kaldığın yerden devam" kaydı için Stremio kimliği (akış adresi değişse de sabit). */
private fun stremioKey(type: String, seriesId: String, videoId: String) = "stremio|$type|$seriesId|$videoId"

/** Film/dizi seçilince: dizi ise bölümler, film ise akışlar. */
private fun Screen.openStremio(item: Stremio.Item) {
    if (item.type == "movie") screenManager.push(StremioStreamsScreen(carContext, item.type, item.id, item.name, item.poster))
    else screenManager.push(StremioEpisodesScreen(carContext, item))
}

private fun Screen.stremioRow(item: Stremio.Item): Row {
    val b = Row.Builder().setTitle(item.name).setBrowsable(true).setOnClickListener { openStremio(item) }
    val prog = if (item.type == "movie") Library.progressText(carContext, stremioKey(item.type, item.id, item.id)) else null
    val sub = listOfNotNull(prog, Stremio.typeName(item.type), item.info.ifBlank { null }).joinToString(" · ")
    if (sub.isNotEmpty()) b.addText(sub)
    val thumb = Thumbs.get(item.poster)
    b.setImage(thumb ?: carContext.icon(R.drawable.ic_movie), Row.IMAGE_TYPE_LARGE)
    return b.build()
}

class StremioCatalogScreen(
    carContext: CarContext,
    private val addon: Stremio.Addon,
    private val cat: Stremio.Catalog,
) : Screen(carContext) {
    private val items = ArrayList<Stremio.Item>()
    private var loading = true
    private var more = true
    private var error: String? = null
    private val pager = Pager(this)

    init { loadMore() }

    private fun loadMore() {
        loading = true
        async({ Stremio.catalog(addon, cat, skip = items.size) }) { r ->
            loading = false
            r.onSuccess { got -> if (got.isEmpty()) more = false; items.addAll(got.filter { n -> items.none { it.id == n.id } }) }
                .onFailure { error = it.message; more = false }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val b = ListTemplate.Builder().setTitle(cat.name).setHeaderAction(Action.BACK)
        if (loading && items.isEmpty()) return b.setLoading(true).build()
        val list = pager.build(items, error?.let { "Yüklenemedi: $it" } ?: "Bu katalog boş") { stremioRow(it) }
        Thumbs.load(carContext, pager.visible(items).mapNotNull { it.poster }) { invalidate() }
        // Son sayfadaysa bir sonraki parti
        val limit = carContext.listLimit()
        if (more && !loading && items.size > limit && pager.visible(items).lastOrNull() == items.last()) loadMore()
        return b.setSingleList(list).build()
    }
}

/** Liste satırı: hazır satır ya da bölüm. */
private class Either(val row: Row?, val ep: Stremio.Video?)

class StremioEpisodesScreen(
    carContext: CarContext,
    private val item: Stremio.Item,
    /** null: tüm sezonlar (birden çok sezon varsa önce sezon listesi gösterilir). */
    private val season: Int? = null,
) : Screen(carContext) {
    private var videos: List<Stremio.Video>? = null
    private val pager = Pager(this)

    init {
        async({ Stremio.videos(carContext, item.type, item.id) }) { r ->
            val all = r.getOrDefault(emptyList())
            videos = if (season != null) all.filter { it.season == season } else all
            // Bölüm yoksa (ör. tek parça içerik) doğrudan akışlara geç.
            if (all.isEmpty()) {
                screenManager.pop()
                screenManager.push(StremioStreamsScreen(carContext, item.type, item.id, item.name, item.poster))
            } else invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val title = if (season != null) "${item.name} · Sezon $season" else item.name
        val b = ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK)
        val v = videos ?: return b.setLoading(true).build()
        val seasons = v.map { it.season }.distinct()
        if (season == null && seasons.size > 1) {
            val list = pager.build(seasons, "Sezon yok") { sn ->
                val n = v.count { it.season == sn }
                Row.Builder()
                    .setTitle(if (sn == 0) "Özel bölümler" else "Sezon $sn")
                    .addText("$n bölüm")
                    .setImage(carContext.icon(R.drawable.ic_folder))
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(StremioEpisodesScreen(carContext, item, sn)) }
                    .build()
            }
            return b.setSingleList(list).build()
        }
        // Bu dizide en son izlenen bölüm → en üstte "Devam et"
        val prefix = "stremio|${item.type}|${item.id}|"
        val progress = Library.progressWithPrefix(carContext, prefix)
        fun label(ep: Stremio.Video) = if (ep.season > 0) "S${ep.season} · B${ep.episode}" else "Bölüm ${ep.episode}"
        fun open(ep: Stremio.Video, auto: String?) = screenManager.push(StremioStreamsScreen(
            carContext, item.type, ep.id, "${item.name} ${label(ep)}", item.poster, seriesId = item.id, autoPick = auto))
        val last = progress.maxByOrNull { it.value.at }
        val cont: Pair<Stremio.Video, Library.Progress?>? = last?.let { (k, pr) ->
            val idx = v.indexOfFirst { it.id == k.removePrefix(prefix) }
            when {
                idx < 0 -> null
                pr.finished -> v.getOrNull(idx + 1)?.let { it to null } // bitti: sonraki bölüm
                else -> v[idx] to pr
            }
        }
        val rows = ArrayList<Row>()
        if (cont != null && season == null) {
            val (ep, pr) = cont
            rows.add(Row.Builder()
                .setTitle("▶ Devam et: ${label(ep)}")
                .addText(if (pr != null) "Kaldığın yer ${Library.fmt(pr.pos)} / ${Library.fmt(pr.dur)}" else "Sıradaki bölüm")
                .setImage(carContext.icon(R.drawable.ic_now))
                .setOnClickListener { open(ep, last.value.stream) }
                .build())
        }
        val list = pager.build(rows.map { Either(it, null) } + v.map { Either(null, it) }, "Bölüm yok") { e ->
            e.row ?: e.ep!!.let { ep ->
                val pr = progress[prefix + ep.id]
                Row.Builder()
                    .setTitle(label(ep) + if (ep.title.isNotBlank()) " — ${ep.title}" else "")
                    .apply {
                        when {
                            pr == null -> Unit
                            pr.finished -> addText("✓ İzlendi")
                            pr.pos > 30_000 -> addText("Kaldı ${Library.fmt(pr.pos)} / ${Library.fmt(pr.dur)}")
                        }
                    }
                    .setImage(carContext.icon(R.drawable.ic_tv))
                    .setBrowsable(true)
                    .setOnClickListener { open(ep, pr?.stream) }
                    .build()
            }
        }
        return b.setSingleList(list).build()
    }
}

class StremioStreamsScreen(
    carContext: CarContext,
    private val type: String,
    private val id: String,
    private val title: String,
    private val poster: String?,
    /** Dizide bölümün ait olduğu dizi (film için null: kendi kimliği). */
    private val seriesId: String? = null,
    /** Devam ederken: önceki seferde seçilen akışın adı; varsa doğrudan oynatılır. */
    private val autoPick: String? = null,
) : Screen(carContext) {
    private var streams: List<Stremio.Stream>? = null
    private val pager = Pager(this)

    init {
        async({ Stremio.streams(carContext, type, id) }) { r ->
            streams = r.getOrDefault(emptyList())
            val pick = autoPick?.let { name -> streams!!.firstOrNull { it.playable && it.name == name } }
            if (pick != null) {
                screenManager.pop()
                start(pick)
            } else invalidate()
        }
    }

    private fun media(st: Stremio.Stream, ref: String, kind: String) =
        Media(kind, title, st.name, ref, poster, st.headers, id = stremioKey(type, seriesId ?: id, id))

    private fun start(st: Stremio.Stream) {
        when {
            st.ytId != null -> play(media(st, "https://www.youtube.com/watch?v=${st.ytId}", Media.YOUTUBE))
            st.url != null -> play(media(st, st.url, Media.STREAM))
            st.externalUrl != null -> { PlayerBus.send(carContext, Cmd.Url(st.externalUrl)); openPlayer() }
            else -> CarToast.makeText(carContext, "Bu akış türü desteklenmiyor", CarToast.LENGTH_SHORT).show()
        }
    }

    override fun onGetTemplate(): Template {
        val b = ListTemplate.Builder().setTitle(title).setHeaderAction(Action.BACK)
        val s = streams ?: return b.setLoading(true).build()
        val list = pager.build(s, "Akış bulunamadı. Akış veren bir eklenti ekleyin (Stremio → Eklentiler).") { st ->
            val note = when {
                st.playable -> st.title
                st.infoHash != null -> "Torrent — desteklenmiyor"
                st.externalUrl != null -> "Tarayıcıda açılır"
                else -> "Desteklenmiyor"
            }
            Row.Builder()
                .setTitle(st.name.ifBlank { st.addon })
                .apply { if (note.isNotBlank()) addText(note) }
                .setImage(carContext.icon(if (st.playable || st.externalUrl != null) R.drawable.ic_now else R.drawable.ic_stop))
                .setOnClickListener { start(st) }
                .build()
        }
        return b.setSingleList(list).build()
    }
}

class StremioSearchScreen(carContext: CarContext) : Screen(carContext) {
    private var query = ""
    private var results: List<Stremio.Item>? = null
    private var loading = false
    private var gen = 0

    override fun onGetTemplate(): Template {
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) { query = searchText }
            override fun onSearchSubmitted(searchText: String) = search(searchText)
        })
            .setSearchHint("Film ya da dizi ara")
            .setInitialSearchText(query)
            .setHeaderAction(Action.BACK)
            .setShowKeyboardByDefault(results == null)
        if (loading) return b.setLoading(true).build()
        val r = results ?: return b.build()
        val list = ItemList.Builder().setNoItemsMessage("\"$query\" bulunamadı")
        r.take(carContext.listLimit()).forEach { list.addItem(stremioRow(it)) }
        Thumbs.load(carContext, r.take(carContext.listLimit()).mapNotNull { it.poster }) { invalidate() }
        return b.setItemList(list.build()).build()
    }

    private fun search(text: String) {
        val q = text.trim()
        if (q.isEmpty()) return
        query = q
        loading = true
        val my = ++gen
        invalidate()
        async({ Stremio.search(carContext, q) }) { r ->
            if (my != gen) return@async
            loading = false
            results = r.getOrDefault(emptyList())
            invalidate()
        }
    }
}

class StremioAddonsScreen(carContext: CarContext) : Screen(carContext) {
    private var addons: List<Pair<String, Stremio.Addon?>>? = null

    init { reload() }

    private fun reload() {
        async({
            val loaded = Stremio.addons(carContext).associateBy { it.url }
            Stremio.urls(carContext).map { it to loaded[it] }
        }) { r -> addons = r.getOrDefault(emptyList()); invalidate() }
    }

    override fun onGetTemplate(): Template {
        setResult(true)
        val b = ListTemplate.Builder().setTitle("Stremio eklentileri").setHeaderAction(Action.BACK)
            .setActionStrip(ActionStrip.Builder()
                .addAction(carContext.action("Ekle", R.drawable.ic_search) {
                    screenManager.pushForResult(StremioAddAddonScreen(carContext)) { reload() }
                })
                .build())
        val a = addons ?: return b.setLoading(true).build()
        val list = ItemList.Builder().setNoItemsMessage("Eklenti yok")
        a.forEach { (url, addon) ->
            list.addItem(Row.Builder()
                .setTitle(addon?.name ?: "Yüklenemedi")
                .addText(url)
                .setImage(carContext.icon(R.drawable.ic_folder))
                .setOnClickListener {
                    screenManager.pushForResult(MessageTemplateScreen(carContext,
                        "\"${addon?.name ?: url}\" eklentisi kaldırılsın mı?", "Kaldır") {
                        Stremio.remove(carContext, url)
                    }) { reload() }
                }
                .build())
        }
        return b.setSingleList(list.build()).build()
    }
}

class StremioAddAddonScreen(carContext: CarContext) : Screen(carContext) {
    private var text = ""
    private var busy = false

    override fun onGetTemplate(): Template {
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) { text = searchText }
            override fun onSearchSubmitted(searchText: String) {
                text = searchText
                busy = true
                invalidate()
                async({ Stremio.add(carContext, searchText) }) { r ->
                    busy = false
                    r.onSuccess {
                        CarToast.makeText(carContext, "Eklendi: ${it.name}", CarToast.LENGTH_LONG).show()
                        setResult(true)
                        screenManager.pop()
                    }.onFailure {
                        CarToast.makeText(carContext, "Eklenemedi: ${it.message ?: it.javaClass.simpleName}", CarToast.LENGTH_LONG).show()
                        invalidate()
                    }
                }
            }
        })
            .setSearchHint("Eklenti adresi (…/manifest.json)")
            .setInitialSearchText(text)
            .setHeaderAction(Action.BACK)
            .setShowKeyboardByDefault(true)
        if (busy) b.setLoading(true)
        return b.build()
    }
}

/** Basit onay ekranı. */
class MessageTemplateScreen(
    carContext: CarContext,
    private val message: String,
    private val confirm: String,
    private val onConfirm: () -> Unit,
) : Screen(carContext) {
    override fun onGetTemplate(): Template = MessageTemplate.Builder(message)
        .setHeaderAction(Action.BACK)
        .addAction(action(confirm) { onConfirm(); setResult(true); screenManager.pop() })
        .addAction(action("Vazgeç") { screenManager.pop() })
        .build()
}
