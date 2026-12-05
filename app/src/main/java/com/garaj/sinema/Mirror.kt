package com.garaj.sinema

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.WindowManager

/**
 * Telefon ekranını (ya da izin penceresinde seçilen tek bir uygulamayı, ör. YouTube)
 * araba ekranına yansıtır. Görüntü PlayerPresentation'daki yüzeye çizilir.
 */
object Mirror {
    private const val TAG = "GarajMirror"
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var appContext: Context? = null

    /** Yansıtılan içeriğin boyutu (en/boy oranı için). */
    @Volatile var contentWidth = 0
        private set
    @Volatile var contentHeight = 0
        private set

    val active: Boolean get() = projection != null

    /** Oynatıcı ekranı dinler: yansıtma başladı/bitti, boyut değişti. */
    var listener: (() -> Unit)? = null

    val media = Media(Media.MIRROR, "Telefon ekranı", "Yansıtılıyor", "mirror://phone")

    /** Telefonda izin penceresini açar. Araba ekranından da çağrılabilir. */
    /** [thenOpen]: izin verilince telefonda açılacak uygulama (ör. YouTube), yansıyan o olur. */
    fun request(context: Context, thenOpen: String? = null): Boolean =
        openOnPhone(context, Intent(context, MirrorActivity::class.java).putExtra("open", thenOpen))

    internal fun start(context: Context, mp: MediaProjection) {
        stop()
        appContext = context.applicationContext
        projection = mp
        val metrics = context.resources.displayMetrics
        val (w, h) = if (Build.VERSION.SDK_INT >= 30) {
            val b = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            b.width() to b.height()
        } else metrics.widthPixels to metrics.heightPixels
        // Yarım çözünürlük yeter ve akıcı kalır.
        contentWidth = (w / 2).coerceAtLeast(2)
        contentHeight = (h / 2).coerceAtLeast(2)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "projection durdu")
                main.post { cleanup() }
            }

            // Telefon yan çevrildi ya da tek uygulama penceresi boyut değiştirdi.
            override fun onCapturedContentResize(width: Int, height: Int) {
                main.post {
                    if (width <= 0 || height <= 0) return@post
                    contentWidth = (width / 2).coerceAtLeast(2)
                    contentHeight = (height / 2).coerceAtLeast(2)
                    display?.resize(contentWidth, contentHeight, metrics.densityDpi / 2)
                    Log.i(TAG, "içerik boyutu ${width}x$height")
                    listener?.invoke()
                }
            }
        }, main)

        display = mp.createVirtualDisplay(
            "GarajMirror", contentWidth, contentHeight, metrics.densityDpi / 2,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main
        )
        Log.i(TAG, "yansıtma başladı ${contentWidth}x$contentHeight")
        PlayerBus.report(NowPlaying(media, NowPlaying.State.PLAYING))
        listener?.invoke()
    }

    /** Araba tarafındaki çizim yüzeyi hazır olduğunda / kaybolduğunda. */
    fun setSurface(s: Surface?) {
        surface = s
        display?.surface = s
    }

    fun stop() {
        projection?.stop()
        cleanup()
    }

    private fun cleanup() {
        val was = projection != null
        display?.release()
        display = null
        projection = null
        appContext?.let { it.stopService(Intent(it, MirrorService::class.java)) }
        if (was) {
            if (PlayerBus.now?.media?.kind == Media.MIRROR) PlayerBus.report(null)
            listener?.invoke()
        }
    }
}

/** İzin penceresini gösteren görünmez ekran (telefonda). */
class MirrorActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 1)
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, MirrorService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
            startForegroundService(i)
            // İstenen uygulamayı telefonda öne getir (ör. YouTube); arabada o görünür.
            intent.getStringExtra("open")?.let { pkg ->
                packageManager.getLaunchIntentForPackage(pkg)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(it)
                }
            }
        }
        finish()
    }
}

/** Android 14+ ekran yansıtma için ön plan hizmeti şart. */
class MirrorService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            Mirror.stop()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("mirror", "Ekran yansıtma", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, MirrorService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "mirror")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Garaj Sinema")
            .setContentText("Telefon ekranı arabaya yansıtılıyor")
            .addAction(Notification.Action.Builder(null, "Durdur", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }

        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (code == 0 || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data)
        if (mp == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        Mirror.start(this, mp)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (Mirror.active) Mirror.stop()
        super.onDestroy()
    }
}
