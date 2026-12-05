package com.garaj.sinema

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Player

/**
 * YouTube benzeri oynatıcı arayüzü (araba ekranındaki video yüzeyine çizilir):
 * ortada ⏮ ⏯ ⏭, altta süre + oynatma çubuğu, üstte başlık + ☆.
 * Tek dokunma: göster/gizle. Sola/sağa çift dokunma: 15 sn geri/ileri.
 */
class VideoOverlay(private val ctx: Context, private val screenH: Float, private val actions: Actions) {

    interface Actions {
        fun toggle()
        fun seekBy(ms: Long)
        fun seekTo(fraction: Float)
        fun previous()
        fun next()
        fun favorite(): Boolean // yeni durum
    }

    private val main = Handler(Looper.getMainLooper())
    val root = FrameLayout(ctx).apply { visibility = View.GONE }
    /** Çift dokunma göstergeleri: arayüz kapalıyken de görünür. */
    val seekLayer = FrameLayout(ctx)
    private val title = TextView(ctx)
    private val fav = ImageView(ctx)
    private val prev = ImageView(ctx)
    private val play = ImageView(ctx)
    private val nextBtn = ImageView(ctx)
    private val time = TextView(ctx)
    private val live = TextView(ctx)
    private val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal)
    /** Çubuğun üstündeki tutamak (YouTube'daki kırmızı nokta): parmakla bire bir hareket eder. */
    private val thumb = View(ctx)
    private val seekHintL = TextView(ctx)
    private val seekHintR = TextView(ctx)
    private val seekHintC = TextView(ctx)
    /** "Kaldığın yerden: 12:34 · Baştan başla" çipi. */
    private val resumeChip = TextView(ctx)

    private var player: Player? = null
    private var isChannel = false
    private val hide = Runnable { if (player?.isPlaying == true) setShown(false) }
    private val tick = object : Runnable {
        override fun run() {
            update()
            if (root.visibility == View.VISIBLE) main.postDelayed(this, 500)
        }
    }

    val shown get() = root.visibility == View.VISIBLE

    init {
        val h = screenH
        fun px(f: Float) = (h * f).toInt()

        // Üst ve alt karartma (yazılar her videoda okunsun)
        root.addView(View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xAA000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.28f), Gravity.TOP))
        root.addView(View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.32f), Gravity.BOTTOM))

        // Üst: başlık (soldaki ☰'nin sağından başlar) + ☆
        title.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.045f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        root.addView(title, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            leftMargin = px(0.17f); rightMargin = px(0.17f); topMargin = px(0.06f)
        })
        fav.apply { setPadding(px(0.02f), px(0.02f), px(0.02f), px(0.02f)) }
        root.addView(fav, FrameLayout.LayoutParams(px(0.1f), px(0.1f), Gravity.TOP or Gravity.END).apply {
            topMargin = px(0.035f); rightMargin = px(0.03f)
        })

        // Orta: ⏮ ⏯ ⏭
        val center = LinearLayout(ctx).apply { gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL }
        fun round(v: ImageView, size: Float, res: Int) {
            v.setImageResource(res)
            v.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
            val p = px(size * 0.22f)
            v.setPadding(p, p, p, p)
            center.addView(v, LinearLayout.LayoutParams(px(size), px(size)).apply { leftMargin = px(0.07f); rightMargin = px(0.07f) })
        }
        round(prev, 0.13f, R.drawable.ic_rew)
        round(play, 0.19f, R.drawable.ic_pause)
        round(nextBtn, 0.13f, R.drawable.ic_fwd)
        root.addView(center, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Çift dokunma göstergeleri
        for ((v, g) in listOf(seekHintL to Gravity.START, seekHintR to Gravity.END)) {
            v.setTextColor(Color.WHITE)
            v.setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.05f)
            v.setTypeface(v.typeface, Typeface.BOLD)
            v.gravity = Gravity.CENTER
            v.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x44FFFFFF) }
            v.visibility = View.GONE
            seekLayer.addView(v, FrameLayout.LayoutParams(px(0.32f), px(0.32f), Gravity.CENTER_VERTICAL or g).apply {
                leftMargin = px(0.12f); rightMargin = px(0.12f)
            })
        }

        // Sürüklerken ortada hedef süre
        seekHintC.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.07f)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply { setColor(0x99000000.toInt()); cornerRadius = h * 0.02f }
            setPadding(px(0.04f), px(0.015f), px(0.04f), px(0.015f))
            visibility = View.GONE
        }
        seekLayer.addView(seekHintC, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        resumeChip.apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.042f)
            background = GradientDrawable().apply { setColor(0xCC202020.toInt()); cornerRadius = h * 0.03f }
            setPadding(px(0.035f), px(0.02f), px(0.035f), px(0.02f))
            visibility = View.GONE
        }
        seekLayer.addView(resumeChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = px(0.17f); bottomMargin = px(0.2f)
        })

        // Alt: süre + CANLI + çubuk
        val bottom = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        time.apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.04f) }
        live.apply {
            text = "● CANLI"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.035f)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply { setColor(0xFFE53935.toInt()); cornerRadius = h * 0.01f }
            setPadding(px(0.015f), px(0.004f), px(0.015f), px(0.004f))
        }
        row.addView(live)
        row.addView(time, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = px(0.015f) })
        bottom.addView(row)
        bar.apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(0xFFFF0033.toInt())
            secondaryProgressTintList = ColorStateList.valueOf(0x88FFFFFF.toInt())
            progressBackgroundTintList = ColorStateList.valueOf(0x44FFFFFF)
        }
        val track = FrameLayout(ctx).apply { clipChildren = false; clipToPadding = false }
        bottom.clipChildren = false
        track.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.05f), Gravity.CENTER_VERTICAL))
        thumb.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFFF0033.toInt()) }
        track.addView(thumb, FrameLayout.LayoutParams(px(0.045f), px(0.045f), Gravity.CENTER_VERTICAL or Gravity.START))
        bottom.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(0.07f)))
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = px(0.17f); rightMargin = px(0.05f); bottomMargin = px(0.04f)
        })
    }

    private fun placeThumb(fraction: Float, big: Boolean) {
        val w = bar.width
        val size = (screenH * (if (big) 0.065f else 0.045f)).toInt()
        if (thumb.layoutParams.width != size) {
            thumb.layoutParams = thumb.layoutParams.apply { width = size; height = size }
        }
        thumb.translationX = w * fraction.coerceIn(0f, 1f) - size / 2f
    }

    fun bind(p: Player?, titleText: String?, channel: Boolean, favorite: Boolean) {
        player = p
        isChannel = channel
        title.text = titleText.orEmpty()
        prev.setImageResource(if (channel) R.drawable.ic_prev else R.drawable.ic_rew)
        nextBtn.setImageResource(if (channel) R.drawable.ic_next else R.drawable.ic_fwd)
        setFav(favorite)
        update()
    }

    private fun setFav(on: Boolean) {
        fav.setImageResource(if (on) R.drawable.ic_star else R.drawable.ic_star_border)
        fav.imageTintList = if (on) ColorStateList.valueOf(Color.rgb(255, 202, 40)) else null
    }

    fun setShown(show: Boolean) {
        main.removeCallbacks(hide)
        root.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            main.removeCallbacks(tick)
            main.post(tick)
            if (player?.isPlaying == true) main.postDelayed(hide, 3500)
        }
    }

    /** Oynatma durumu değişti: duraklatınca arayüz açık kalsın. */
    fun onPlayingChanged(playing: Boolean) {
        play.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        if (!playing && player?.playbackState == Player.STATE_READY) setShown(true)
        else if (playing && shown) { main.removeCallbacks(hide); main.postDelayed(hide, 3500) }
    }

    private fun update() {
        val p = player ?: return
        if (scrubbing) return
        play.setImageResource(if (p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING)) R.drawable.ic_pause else R.drawable.ic_play)
        val dur = p.duration
        val isLive = p.isCurrentMediaItemLive || dur == C.TIME_UNSET
        live.visibility = if (isLive) View.VISIBLE else View.GONE
        bar.visibility = if (isLive) View.INVISIBLE else View.VISIBLE
        thumb.visibility = bar.visibility
        if (isLive) {
            time.text = ""
        } else {
            val pos = p.currentPosition
            time.text = "${fmt(pos)} / ${fmt(dur)}"
            bar.progress = (pos * 1000 / dur.coerceAtLeast(1)).toInt()
            bar.secondaryProgress = (p.bufferedPosition * 1000 / dur.coerceAtLeast(1)).toInt()
            placeThumb(pos.toFloat() / dur.coerceAtLeast(1), false)
        }
    }

    // --- Dokunma ---
    private var lastTap = 0L
    private var lastSide = 0
    private var streak = 0
    private val single = Runnable { setShown(!shown) }

    private val hideResume = Runnable { resumeChip.visibility = View.GONE }

    fun showResume(pos: Long) {
        resumeChip.text = "▶ Kaldığın yerden: ${fmt(pos)}   ·   ⟲ Baştan başla"
        resumeChip.visibility = View.VISIBLE
        main.removeCallbacks(hideResume)
        main.postDelayed(hideResume, 8000)
    }

    /** Araba ekranındaki dokunma (pencere koordinatı). */
    fun onTap(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        if (hit(resumeChip, x, y)) { // Baştan başla
            actions.seekTo(0f)
            resumeChip.visibility = View.GONE
            main.postDelayed({ update() }, 150)
            return
        }
        // Arayüz açıkken düğmeler hemen çalışır.
        if (shown) {
            when {
                hit(play, x, y) -> { actions.toggle(); keepOpen(); return }
                hit(prev, x, y) -> { if (isChannel) actions.previous() else seek(-1, false); keepOpen(); return }
                hit(nextBtn, x, y) -> { if (isChannel) actions.next() else seek(1, false); keepOpen(); return }
                hit(fav, x, y) -> { setFav(actions.favorite()); keepOpen(); return }
                hitBar(x, y) -> {
                    val r = rect(bar)
                    val f = ((x - r.left) / r.width()).coerceIn(0f, 1f)
                    placeThumb(f, false)
                    bar.progress = (f * 1000).toInt()
                    actions.seekTo(f)
                    keepOpen(); main.postDelayed({ update() }, 150); return
                }
            }
        }
        val loc = rect(seekLayer)
        val side = when {
            x < loc.left + loc.width() / 3f -> -1
            x > loc.left + loc.width() * 2 / 3f -> 1
            else -> 0
        }
        val window = if (streak > 0) 700L else 350L
        val elapsed = now - lastTap
        if (side != 0 && side == lastSide && elapsed < window && !isChannel) {
            // Çift (ve devam eden) dokunma: 15 sn
            main.removeCallbacks(single)
            streak++
            seek(side, true)
            lastTap = now
            return
        }
        streak = 0
        lastTap = now
        lastSide = side
        main.removeCallbacks(single)
        main.postDelayed(single, 300)
    }

    private fun seek(side: Int, showHint: Boolean) {
        actions.seekBy(side * 15_000L)
        if (showHint) {
            val v = if (side < 0) seekHintL else seekHintR
            val total = 15 * maxOf(1, streak)
            v.text = if (side < 0) "« $total sn" else "$total sn »"
            v.visibility = View.VISIBLE
            main.removeCallbacksAndMessages(v)
            main.postAtTime({ v.visibility = View.GONE }, v, SystemClock.uptimeMillis() + 800)
        }
        main.postDelayed({ update() }, 150)
    }

    private fun keepOpen() {
        main.removeCallbacks(hide)
        if (player?.isPlaying == true) main.postDelayed(hide, 3500)
    }

    private fun rect(v: View): Rect {
        val l = IntArray(2)
        v.getLocationInWindow(l)
        return Rect(l[0], l[1], l[0] + v.width, l[1] + v.height)
    }

    private fun hit(v: View, x: Float, y: Float): Boolean {
        if (v.visibility != View.VISIBLE) return false
        val r = rect(v)
        val pad = (screenH * 0.03f).toInt() // parmak için biraz pay
        r.inset(-pad, -pad)
        return r.contains(x.toInt(), y.toInt())
    }

    private fun hitBar(x: Float, y: Float): Boolean {
        if (bar.visibility != View.VISIBLE) return false
        val r = rect(bar)
        r.inset(0, -(screenH * 0.05f).toInt())
        return r.contains(x.toInt(), y.toInt())
    }

    // --- Sürükleyerek sarma (çubuk boyunca) ---
    private var scrubbing = false
    private var scrubPos = 0L
    private val commit = Runnable {
        scrubbing = false
        actions.seekTo(scrubPos.toFloat() / (player?.duration ?: 1).coerceAtLeast(1))
        seekHintC.visibility = View.GONE
        keepOpen()
        main.postDelayed({ update() }, 150)
    }

    /** Araba ekranında sürükleme: yatay hareket çubuğu kaydırır, bırakınca oraya atlar. */
    fun onScroll(dx: Float, dy: Float) {
        val p = player ?: return
        val dur = p.duration
        if (dur <= 0 || p.isCurrentMediaItemLive) return
        if (!scrubbing) {
            if (kotlin.math.abs(dx) < kotlin.math.abs(dy)) return // dikey hareket: yok say
            scrubbing = true
            scrubPos = p.currentPosition
            main.removeCallbacks(single)
            if (!shown) setShown(true)
        }
        val w = bar.width.takeIf { it > 0 } ?: root.width.coerceAtLeast(1)
        // distanceX = önceki - şimdiki: parmak sağa gidince negatif → ileri.
        scrubPos = (scrubPos - (dx / w * dur).toLong()).coerceIn(0, dur)
        bar.progress = (scrubPos * 1000 / dur).toInt()
        placeThumb(scrubPos.toFloat() / dur, true)
        time.text = "${fmt(scrubPos)} / ${fmt(dur)}"
        seekHintC.text = "${fmt(scrubPos)} / ${fmt(dur)}"
        seekHintC.visibility = View.VISIBLE
        main.removeCallbacks(hide)
        main.removeCallbacks(commit)
        main.postDelayed(commit, 350)
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
    }

    private fun fmt(ms: Long): String {
        if (ms < 0 || ms == C.TIME_UNSET) return "0:00"
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
