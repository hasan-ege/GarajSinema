package com.garaj.sinema

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper

/** Telefon ekranı, araba menüsü ve oynatıcı arasındaki komutlar. */
sealed class Cmd {
    data class Play(val media: Media) : Cmd()
    data class Channel(val index: Int) : Cmd()
    data class ChannelStep(val delta: Int) : Cmd()
    /** Eski yol: YouTube araması gibi düz web sayfaları (yedek). */
    data class Url(val url: String) : Cmd()
    object Toggle : Cmd()
    data class Seek(val seconds: Int) : Cmd()
    object Back : Cmd()
    object Forward : Cmd()
    /** Web sayfasındaki odaklı yazı kutusuna metin yaz (+ Enter). */
    data class TypeText(val text: String) : Cmd()
    object Reload : Cmd()
    /** Kontroller açıldı: başlığı kısa süre göster. */
    object ShowInfo : Cmd()
    /** Açık web sayfasını ana menüye sabitle. */
    object PinPage : Cmd()

    companion object {
        fun file(uri: Uri, title: String = "Video") = Play(Media(Media.FILE, title, "Telefondaki video", uri.toString()))
    }
}

/** Oynatıcının o anki durumu; araba ekranı bunu gösterir. */
data class NowPlaying(
    val media: Media,
    val state: State,
    val channelIndex: Int = -1,
    val message: String? = null,
) {
    enum class State { LOADING, PLAYING, PAUSED, ERROR }
}

object PlayerBus {
    /** Araba ekranı (oynatıcı) açıkken komutları dinler. */
    var listener: ((Cmd) -> Unit)? = null

    @Volatile var now: NowPlaying? = null
        private set

    /** Web sayfasında bir yazı kutusuna dokunuldu: araba klavyesi açılsın (mevcut metinle). */
    var keyboardRequest: ((String) -> Unit)? = null
    /** Araba ekranında videoya dokunuldu (oynatıcı ekranı kontrolleri gösterir). */
    var surfaceTap: (() -> Unit)? = null
    fun requestKeyboard(current: String) = main.post { keyboardRequest?.invoke(current) }

    private val main = Handler(Looper.getMainLooper())
    private val watchers = LinkedHashSet<(NowPlaying?) -> Unit>()

    fun watch(w: (NowPlaying?) -> Unit) { watchers.add(w) }
    fun unwatch(w: (NowPlaying?) -> Unit) { watchers.remove(w) }

    /** Oynatıcı tarafından çağrılır. */
    fun report(n: NowPlaying?) {
        now = n
        main.post { watchers.toList().forEach { it(n) } }
    }

    fun send(context: Context, cmd: Cmd) {
        val c = context.applicationContext
        when (cmd) {
            is Cmd.Play -> {
                save(c, "media", cmd.media.toJson().toString())
                Library.addRecent(c, cmd.media)
            }
            is Cmd.Url -> save(c, "url", cmd.url)
            is Cmd.Channel -> {
                val ch = Channels.get(c).getOrNull(cmd.index) ?: return
                save(c, "channel", cmd.index.toString())
                Library.addRecent(c, Media.channel(ch))
            }
            is Cmd.ChannelStep -> {
                // Kanal ileri/geri: son izlenen kanaldan devam et.
                val size = Channels.get(c).size
                if (size == 0) return
                val cur = currentChannel(c)
                val next = if (cur < 0) 0 else Math.floorMod(cur + cmd.delta, size)
                send(c, Cmd.Channel(next))
                return
            }
            else -> Unit
        }
        listener?.invoke(cmd)
    }

    /** Bir Media'yı oynatır; IPTV kanalıysa kanal sırasını bulup kanal zaplamayı da açar. */
    fun play(context: Context, m: Media) {
        if (m.kind == Media.CHANNEL) {
            val i = Channels.indexOfUrl(context, m.ref)
            if (i >= 0) return send(context, Cmd.Channel(i))
        }
        send(context, Cmd.Play(m))
    }

    fun currentChannel(context: Context): Int {
        val p = prefs(context)
        return if (p.getString("type", null) == "channel") p.getString("value", null)?.toIntOrNull() ?: -1 else -1
    }

    /** Son seçilen kaynak; araba ekranı açılınca otomatik yüklenir. */
    fun last(context: Context): Cmd? {
        val p = prefs(context)
        val value = p.getString("value", null) ?: return null
        return when (p.getString("type", null)) {
            "media" -> try { Cmd.Play(Media.fromJson(org.json.JSONObject(value))) } catch (_: Exception) { null }
            "file" -> Cmd.file(Uri.parse(value)) // 1.0 sürümünden kalan kayıt
            "url" -> Cmd.Url(value)
            "channel" -> value.toIntOrNull()?.let { Cmd.Channel(it) }
            else -> null
        }
    }

    private fun save(context: Context, type: String, value: String) {
        prefs(context).edit().putString("type", type).putString("value", value).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("garaj_sinema", Context.MODE_PRIVATE)
}
