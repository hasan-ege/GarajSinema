package com.garaj.sinema

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.util.concurrent.Executors

/** Araba ekranında gösterilen içerik: video/IPTV/YouTube oynatıcı (+ yedek web görünümü). */
@OptIn(UnstableApi::class)
class PlayerPresentation(context: Context, display: Display) : Presentation(context, display) {

    private lateinit var root: FrameLayout
    private lateinit var stage: FrameLayout
    private var area: android.graphics.Rect? = null
    private lateinit var playerView: PlayerView
    private lateinit var web: WebView
    private lateinit var fullscreen: FrameLayout
    private lateinit var hintBox: LinearLayout
    private lateinit var spinner: ProgressBar
    private lateinit var hint: TextView
    private lateinit var title: TextView
    private lateinit var mirrorFrame: AspectRatioFrameLayout
    private lateinit var overlay: VideoOverlay
    private var player: ExoPlayer? = null
    private var current: Media? = null
    private var currentIndex = -1
    private var currentUrl: String? = null
    private var triedTs = false
    private var token = 0
    private var pageIcon: android.graphics.Bitmap? = null
    val webVisible: Boolean get() = ::web.isInitialized && web.visibility == View.VISIBLE
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private val handler = Handler(Looper.getMainLooper())
    private val hideTitle = Runnable { title.visibility = View.GONE }
    private val worker = Executors.newSingleThreadExecutor()

    // IPTV sunucularının çoğu VLC gibi görünen istemcileri kabul eder.
    private val iptvHttp = DefaultHttpDataSource.Factory()
        .setUserAgent("VLC/3.0.20 LibVLC/3.0.20")
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15000)
        .setReadTimeoutMs(20000)
    private val ytHttp = DefaultHttpDataSource.Factory()
        .setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0")
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15000)
        .setReadTimeoutMs(20000)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val dp = context.resources.displayMetrics.density
        // Yazı boyları ekran yüksekliğine oranlı: sanal ekranın yoğunluğundan bağımsız.
        val screenH = display.mode.physicalHeight.toFloat()

        root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        stage = FrameLayout(context)
        root.addView(stage, FrameLayout.LayoutParams(match, match))
        applyArea()

        playerView = PlayerView(context).apply {
            useController = false
            visibility = View.GONE
            setShutterBackgroundColor(Color.BLACK)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        stage.addView(playerView, FrameLayout.LayoutParams(match, match))

        web = WebView(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            // Sayfadaki yazı kutusuna dokunulunca araba klavyesini açtırmak için.
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun onInputFocus(value: String?) = PlayerBus.requestKeyboard(value.orEmpty())
            }, "GarajBridge")
            webViewClient = object : WebViewClient() {
                // YouTube uygulamasına yönlendirmeleri engelle, sayfada kal.
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                    val s = r.url.scheme
                    return !(s == "http" || s == "https")
                }

                override fun onPageFinished(v: WebView, url: String) {
                    if (v.visibility != View.VISIBLE || url.startsWith("about:")) return
                    reportWeb(url, v.title)
                    Library.addWebHistory(context, v.title.orEmpty(), url)
                    v.evaluateJavascript(FOCUS_JS, null)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                    customView = view
                    customCallback = callback
                    fullscreen.addView(view, FrameLayout.LayoutParams(match, match))
                    fullscreen.visibility = View.VISIBLE
                }

                override fun onHideCustomView() = exitFullscreen()

                override fun onReceivedIcon(view: WebView, icon: android.graphics.Bitmap?) {
                    pageIcon = icon
                }
            }
        }
        stage.addView(web, FrameLayout.LayoutParams(match, match))

        fullscreen = FrameLayout(context).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
        }
        stage.addView(fullscreen, FrameLayout.LayoutParams(match, match))

        // Telefon ekranı yansıtma: oranı koruyarak ortada gösterilir.
        mirrorFrame = AspectRatioFrameLayout(context).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            visibility = View.GONE
        }
        val mirrorView = android.view.SurfaceView(context)
        mirrorView.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(h: android.view.SurfaceHolder) = Mirror.setSurface(h.surface)
            override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, hh: Int) = Mirror.setSurface(h.surface)
            override fun surfaceDestroyed(h: android.view.SurfaceHolder) = Mirror.setSurface(null)
        })
        mirrorFrame.addView(mirrorView, FrameLayout.LayoutParams(match, match))
        stage.addView(mirrorFrame, FrameLayout.LayoutParams(match, match, Gravity.CENTER))

        // YouTube benzeri oynatıcı arayüzü
        overlay = VideoOverlay(context, screenH, object : VideoOverlay.Actions {
            override fun toggle() { player?.let { it.playWhenReady = !it.playWhenReady } }
            override fun seekBy(ms: Long) { player?.let { it.seekTo((it.currentPosition + ms).coerceAtLeast(0)) } }
            override fun seekTo(fraction: Float) {
                player?.let { p -> if (p.duration > 0) p.seekTo((p.duration * fraction).toLong()) }
            }
            override fun previous() = PlayerBus.send(context, Cmd.ChannelStep(-1))
            override fun next() = PlayerBus.send(context, Cmd.ChannelStep(1))
            override fun favorite(): Boolean = current?.let { Library.toggleFavorite(context, it) } ?: false
        })
        stage.addView(overlay.seekLayer, FrameLayout.LayoutParams(match, match))
        stage.addView(overlay.root, FrameLayout.LayoutParams(match, match))

        hintBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        spinner = ProgressBar(context).apply { visibility = View.GONE }
        hintBox.addView(spinner, LinearLayout.LayoutParams((screenH * 0.08f).toInt(), (screenH * 0.08f).toInt()).apply {
            bottomMargin = (16 * dp).toInt()
        })
        hint = TextView(context).apply {
            text = "Garaj Sinema\n\nSoldaki menüden bir kanal, video\nya da YouTube seçin."
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, screenH * 0.045f)
            gravity = Gravity.CENTER
        }
        hintBox.addView(hint)
        stage.addView(hintBox, FrameLayout.LayoutParams(match, match))

        title = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, screenH * 0.04f)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.argb(190, 0, 0, 0))
                cornerRadius = 12 * dp
            }
            val p = (14 * dp).toInt()
            setPadding(p, p / 2, p, p / 2)
            visibility = View.GONE
        }
        stage.addView(title, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { setMargins(24, 24, 24, 24) })

        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, iptvHttp)))
            // Medya ses odağı iste: Android Auto arabanın hoparlörüne bu uygulamanın sesini verir,
            // başka bir uygulama (ör. YouTube Music) çalıyorsa onu durdurur.
            .setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = onError(error)
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                overlay.onPlayingChanged(isPlaying)
                if (!isPlaying) saveProgress()
                reportState()
            }
            override fun onPlaybackStateChanged(state: Int) = reportState()
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = reportState()
        })
        p.addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger("GarajPlayer"))
        player = p
        playerView.player = p

        handler.postDelayed(saveTick, 5000)
        PlayerBus.listener = ::handle
        Mirror.listener = { handler.post { updateMirror() } }
        if (Mirror.active) updateMirror() else PlayerBus.last(context)?.let(::handle)
    }

    override fun onStop() {
        saveProgress()
        handler.removeCallbacks(saveTick)
        overlay.release()
        PlayerBus.listener = null
        Mirror.listener = null
        Mirror.setSurface(null)
        token++
        handler.removeCallbacks(hideTitle)
        playerView.player = null
        player?.release()
        player = null
        web.loadUrl("about:blank")
        PlayerBus.report(null)
        super.onStop()
    }

    override fun dismiss() {
        worker.shutdownNow()
        super.dismiss()
    }

    private fun handle(cmd: Cmd) {
        if (Mirror.active && (cmd is Cmd.Play || cmd is Cmd.Channel || cmd is Cmd.Url)) {
            Mirror.stop()
            mirrorFrame.visibility = View.GONE
        }
        when (cmd) {
            is Cmd.Play -> when (cmd.media.kind) {
                Media.YOUTUBE -> playYoutube(cmd.media)
                else -> playDirect(cmd.media, -1)
            }
            is Cmd.Channel -> {
                val ch = Channels.get(context).getOrNull(cmd.index) ?: return
                playDirect(Media.channel(ch), cmd.index)
            }
            is Cmd.Url -> {
                token++
                player?.stop()
                playerView.visibility = View.GONE
                hintBox.visibility = View.GONE
                overlay.setShown(false)
                web.visibility = View.VISIBLE
                web.loadUrl(cmd.url)
                current = null
                reportWeb(cmd.url, web.title)
            }
            Cmd.Toggle -> if (playerView.visibility == View.VISIBLE) {
                player?.let { it.playWhenReady = !it.playWhenReady }
            } else {
                js("if(v){if(v.paused)v.play();else v.pause();}")
            }
            is Cmd.Seek -> if (playerView.visibility == View.VISIBLE) {
                player?.let { it.seekTo((it.currentPosition + cmd.seconds * 1000L).coerceAtLeast(0)) }
            } else {
                js("if(v){v.currentTime=Math.max(0,v.currentTime+(${cmd.seconds}));}")
            }
            Cmd.Back -> when {
                customView != null -> exitFullscreen()
                web.visibility == View.VISIBLE && web.canGoBack() -> web.goBack()
            }
            Cmd.Reload -> if (web.visibility == View.VISIBLE) web.reload()
            Cmd.ShowInfo -> (current?.title ?: if (web.visibility == View.VISIBLE) web.title else null)?.let { showTitle(it) }
            Cmd.PinPage -> if (web.visibility == View.VISIBLE) pinPage()
            Cmd.Forward -> if (web.visibility == View.VISIBLE && web.canGoForward()) web.goForward()
            is Cmd.TypeText -> if (web.visibility == View.VISIBLE) {
                web.evaluateJavascript(typeJs(cmd.text), null)
            }
            is Cmd.ChannelStep -> Unit // PlayerBus kanala çevirir
        }
    }

    /** Kanal, dosya ya da doğrudan video adresi. */
    private fun playDirect(m: Media, index: Int) {
        val p = player ?: return
        token++
        showVideoArea(m, index)
        currentUrl = m.ref
        triedTs = false
        startUrl(p, m.ref, m.headers)
        resume(p, m)
    }

    // --- Kaldığın yerden devam ---
    private val saveTick = object : Runnable {
        override fun run() {
            saveProgress()
            handler.postDelayed(this, 5000)
        }
    }

    /** O anki konumu kaydet (canlı yayınlar hariç). */
    private fun saveProgress() {
        val p = player ?: return
        val m = current ?: return
        val dur = p.duration
        if (dur <= 0 || dur == androidx.media3.common.C.TIME_UNSET || p.isCurrentMediaItemLive) return
        val pos = p.currentPosition
        if (pos < 5_000) return
        Library.saveProgress(context, m.key, pos, dur, m.sub)
    }

    /** Daha önce yarıda kaldıysa oradan başlat; "Baştan başla" çipini göster. */
    private fun resume(p: ExoPlayer, m: Media) {
        val pr = Library.progress(context, m.key) ?: return
        if (pr.pos > 30_000 && !pr.finished) {
            p.seekTo(pr.pos)
            overlay.showResume(pr.pos)
        }
    }

    /** YouTube: akış adresleri arka planda çözülür, sonra ExoPlayer'da oynar. */
    private fun playYoutube(m: Media) {
        val p = player ?: return
        val my = ++token
        showVideoArea(m, -1)
        p.stop()
        p.clearMediaItems()
        loading("YouTube açılıyor…\n${m.title}")
        PlayerBus.report(NowPlaying(m, NowPlaying.State.LOADING))
        worker.execute {
            val result = runCatching { YouTube.resolve(m.ref) }
            handler.post {
                if (my != token || player == null) return@post
                result.onSuccess { src ->
                    currentUrl = null
                    val source = when {
                        src.hls != null -> HlsMediaSource.Factory(ytHttp).createMediaSource(MediaItem.fromUri(src.hls))
                        src.video != null && src.audio != null -> MergingMediaSource(
                            true,
                            ProgressiveMediaSource.Factory(ytHttp).createMediaSource(MediaItem.fromUri(src.video)),
                            ProgressiveMediaSource.Factory(ytHttp).createMediaSource(MediaItem.fromUri(src.audio)),
                        )
                        else -> ProgressiveMediaSource.Factory(ytHttp).createMediaSource(MediaItem.fromUri(src.muxed!!))
                    }
                    p.setMediaSource(source)
                    p.prepare()
                    p.playWhenReady = true
                    resume(p, m)
                }.onFailure { e ->
                    // Yedek: YouTube'un mobil sayfası.
                    hintBox.visibility = View.GONE
                    playerView.visibility = View.GONE
                    web.visibility = View.VISIBLE
                    web.loadUrl(m.ref.replace("://www.", "://m.").replace("://youtube.", "://m.youtube."))
                    PlayerBus.report(NowPlaying(m, NowPlaying.State.ERROR, message = "Web sayfasıyla açıldı: ${e.message ?: e.javaClass.simpleName}"))
                }
            }
        }
    }

    private fun showVideoArea(m: Media, index: Int) {
        saveProgress() // önceki videonun konumu
        exitFullscreen()
        web.loadUrl("about:blank")
        web.visibility = View.GONE
        hintBox.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        current = m
        currentIndex = index
        overlay.bind(player, m.title, index >= 0, Library.isFavorite(context, m))
        overlay.setShown(true)
    }

    private fun startUrl(p: ExoPlayer, url: String, headers: Map<String, String> = emptyMap()) {
        iptvHttp.setDefaultRequestProperties(headers)
        val item = MediaItem.Builder().setUri(url)
        if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
            item.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        p.setMediaItem(item.build())
        p.prepare()
        p.playWhenReady = true
    }

    private fun reportState() {
        if (Mirror.active) return
        val p = player ?: return
        val m = current ?: return
        val state = when {
            p.playbackState == Player.STATE_BUFFERING || (p.playbackState == Player.STATE_IDLE && p.playWhenReady) ->
                NowPlaying.State.LOADING
            p.isPlaying -> NowPlaying.State.PLAYING
            else -> NowPlaying.State.PAUSED
        }
        if (state == NowPlaying.State.PLAYING) hintBox.visibility = View.GONE
        val prev = PlayerBus.now
        if (prev?.state == NowPlaying.State.ERROR && prev.media == m && state != NowPlaying.State.PLAYING) return
        PlayerBus.report(NowPlaying(m, state, currentIndex))
    }

    private fun onError(error: PlaybackException) {
        val url = currentUrl
        val p = player ?: return
        // Bazı sunucular HLS (.m3u8) vermez; aynı kanalı .ts olarak bir kez dene.
        if (url != null && !triedTs && url.contains(".m3u8")) {
            triedTs = true
            startUrl(p, url.replace(".m3u8", ".ts"), current?.headers.orEmpty())
            return
        }
        playerView.visibility = View.GONE
        spinner.visibility = View.GONE
        hint.text = "Yayın açılamadı.\n(${error.errorCodeName})\n\nBaşka bir kanal deneyin."
        hintBox.visibility = View.VISIBLE
        current?.let { PlayerBus.report(NowPlaying(it, NowPlaying.State.ERROR, currentIndex, error.errorCodeName)) }
    }

    /** Tarayıcı açıkken araba menüsüne "web modu" bilgisini ver (Geri/İleri/Adres düğmeleri). */
    private fun reportWeb(url: String, pageTitle: String?) {
        val host = android.net.Uri.parse(url).host.orEmpty()
        PlayerBus.report(NowPlaying(Media(Media.WEB, pageTitle?.takeIf { it.isNotBlank() } ?: host, host, url), NowPlaying.State.PLAYING))
    }

    /** Yansıtma başladı/bitti ya da telefonun yönü değişti. */
    private fun updateMirror() {
        if (Mirror.active) {
            token++
            overlay.setShown(false)
            current = null // önce: durdurma olayı eski içeriği "yükleniyor" diye yayınlamasın
            player?.stop()
            web.loadUrl("about:blank")
            web.visibility = View.GONE
            playerView.visibility = View.GONE
            hintBox.visibility = View.GONE
            title.visibility = View.GONE
            current = null
            if (Mirror.contentHeight > 0) {
                mirrorFrame.setAspectRatio(Mirror.contentWidth.toFloat() / Mirror.contentHeight)
            }
            mirrorFrame.visibility = View.VISIBLE
            PlayerBus.report(NowPlaying(Mirror.media, NowPlaying.State.PLAYING))
        } else if (mirrorFrame.visibility == View.VISIBLE) {
            mirrorFrame.visibility = View.GONE
            spinner.visibility = View.GONE
            hint.text = "Yansıtma durdu.\n\n☰ ile menüden bir şey seçin."
            hintBox.visibility = View.VISIBLE
        }
    }

    /** Açık sayfayı simgesiyle birlikte ana menüye sabitler. */
    private fun pinPage() {
        val url = web.url ?: return
        val icon = pageIcon?.let { bmp ->
            try {
                val f = java.io.File(context.filesDir, "pin_${url.hashCode()}.png")
                f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                f.absolutePath
            } catch (_: Exception) { null }
        }
        Library.pin(context, web.title.orEmpty(), url, icon)
    }

    private fun loading(text: String) {
        spinner.visibility = View.VISIBLE
        hint.text = text
        hintBox.visibility = View.VISIBLE
    }

    private fun showTitle(s: String) {
        title.text = s
        title.visibility = View.VISIBLE
        handler.removeCallbacks(hideTitle)
        handler.postDelayed(hideTitle, 4000)
    }

    /**
     * Android Auto yüzeyin bir kısmını kendi kartlarıyla (ör. sağdaki medya kartı) örtebilir.
     * Videoyu yalnızca görünen alana sığdır.
     */
    fun setVisibleArea(r: android.graphics.Rect) {
        area = android.graphics.Rect(r)
        if (::stage.isInitialized) applyArea()
    }

    private fun applyArea() {
        val r = area ?: return
        val w = root.width.takeIf { it > 0 } ?: display.mode.physicalWidth
        val h = root.height.takeIf { it > 0 } ?: display.mode.physicalHeight
        if (r.isEmpty || r.width() < 100 || r.height() < 100) return
        android.util.Log.i("GarajDisplay", "alan=$r yüzey=${w}x$h")
        stage.layoutParams = FrameLayout.LayoutParams(r.width(), r.height()).apply {
            leftMargin = r.left
            topMargin = r.top
            rightMargin = (w - r.right).coerceAtLeast(0)
            bottomMargin = (h - r.bottom).coerceAtLeast(0)
        }
    }

    private fun js(body: String) {
        web.evaluateJavascript("(function(){var v=document.querySelector('video');$body})()", null)
    }

    private fun exitFullscreen() {
        customView?.let { fullscreen.removeView(it) }
        customView = null
        fullscreen.visibility = View.GONE
        customCallback?.onCustomViewHidden()
        customCallback = null
    }

    fun click(x: Float, y: Float) {
        // Video oynarken dokunma oynatıcı arayüzüne gider (tek: göster/gizle, çift: ±15 sn).
        if (::web.isInitialized && web.visibility != View.VISIBLE && playerView.visibility == View.VISIBLE) {
            overlay.onTap(x, y)
            return
        }
        val target = window?.decorView ?: return
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0)
        target.dispatchTouchEvent(down)
        target.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    // --- Araba ekranında sürükleme: WebView'a gerçek parmak hareketi gibi ilet ---
    private var dragDown = 0L
    private var dragX = 0f
    private var dragY = 0f
    private val endDrag = Runnable { finishDrag() }

    private fun webTouch(action: Int, x: Float, y: Float) {
        val e = MotionEvent.obtain(dragDown, SystemClock.uptimeMillis(), action, x, y, 0)
        web.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun finishDrag() {
        if (dragDown == 0L) return
        webTouch(MotionEvent.ACTION_UP, dragX, dragY)
        dragDown = 0L
    }

    fun scroll(dx: Float, dy: Float) {
        if (web.visibility != View.VISIBLE && playerView.visibility == View.VISIBLE) {
            overlay.onScroll(dx, dy) // videoda: sürükleyerek sar
            return
        }
        if (web.visibility != View.VISIBLE || customView != null) return
        val w = web.width.toFloat()
        val h = web.height.toFloat()
        if (dragDown == 0L) {
            dragDown = SystemClock.uptimeMillis()
            dragX = w / 2
            dragY = h / 2
            webTouch(MotionEvent.ACTION_DOWN, dragX, dragY)
        }
        // onScroll mesafesi "önceki - şimdiki" konumdur; parmak ters yönde ilerler.
        dragX = (dragX - dx).coerceIn(1f, w - 1)
        dragY = (dragY - dy).coerceIn(1f, h - 1)
        webTouch(MotionEvent.ACTION_MOVE, dragX, dragY)
        handler.removeCallbacks(endDrag)
        handler.postDelayed(endDrag, 120)
        // Kenara dayandıysa sürüklemeyi bitirip ortadan yeniden başlat.
        if (dragY <= 1f || dragY >= h - 1 || dragX <= 1f || dragX >= w - 1) {
            handler.removeCallbacks(endDrag)
            finishDrag()
        }
    }

    fun fling(vx: Float, vy: Float) {
        if (web.visibility != View.VISIBLE || customView != null) return
        handler.removeCallbacks(endDrag)
        finishDrag()
        web.flingScroll(-vx.toInt(), -vy.toInt())
    }

    fun zoom(factor: Float) {
        if (web.visibility == View.VISIBLE && factor > 0f) web.zoomBy(factor.coerceIn(0.5f, 2f))
    }

    /** Odaklı (yoksa ilk görünen) yazı kutusuna metni yazar ve Enter'a basar / formu gönderir. */
    private fun typeJs(text: String): String {
        val q = org.json.JSONObject.quote(text)
        return """(function(){
  var t=$q, e=document.activeElement;
  var ok=function(x){return x&&(x.tagName=='TEXTAREA'||(x.tagName=='INPUT'&&!/^(button|submit|checkbox|radio|hidden|file|image|range|color)$/i.test(x.type))||x.isContentEditable);};
  if(!ok(e)){var l=document.querySelectorAll('input,textarea,[contenteditable=true]');for(var i=0;i<l.length;i++){if(ok(l[i])&&l[i].offsetParent!==null){e=l[i];break;}}}
  if(!ok(e))return;
  e.focus();
  if(e.isContentEditable){e.textContent=t;}else{
    var p=Object.getPrototypeOf(e),d=Object.getOwnPropertyDescriptor(p,'value');
    if(d&&d.set)d.set.call(e,t);else e.value=t;}
  e.dispatchEvent(new Event('input',{bubbles:true}));
  e.dispatchEvent(new Event('change',{bubbles:true}));
  ['keydown','keypress','keyup'].forEach(function(k){e.dispatchEvent(new KeyboardEvent(k,{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));});
  if(e.form&&e.tagName!='TEXTAREA'){if(e.form.requestSubmit)e.form.requestSubmit();else e.form.submit();}
})()"""
    }

    private companion object {
        /** Yazı kutusuna dokunulunca köprüye haber verir (bir kez kurulur). */
        const val FOCUS_JS = """(function(){
  if(window.__garaj)return; window.__garaj=1;
  document.addEventListener('focusin',function(ev){var x=ev.target;
    if(x&&(x.tagName=='TEXTAREA'||(x.tagName=='INPUT'&&!/^(button|submit|checkbox|radio|hidden|file|image|range|color)$/i.test(x.type))||x.isContentEditable)){
      try{GarajBridge.onInputFocus(x.value||x.textContent||'');}catch(e){}}},true);
})()"""
    }
}
